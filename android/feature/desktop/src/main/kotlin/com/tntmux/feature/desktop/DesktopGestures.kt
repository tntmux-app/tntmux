package com.tntmux.feature.desktop

import kotlin.math.abs

/**
 * One fullscreen tile swipe: horizontal-dominant motion past slop claims it, and the strip then
 * follows the finger; [settleDirection] decides on release. Another pointer cancels it.
 */
internal class NavigationSwipe(private val slop: Float) {
    private var invalid = false
    var claimed = false
        private set

    fun additionalPointer() {
        invalid = true
    }

    fun move(dx: Float, dy: Float): Boolean {
        if (!claimed && !invalid && abs(dx) > slop && abs(dx) >= 1.25f * abs(dy)) claimed = true
        return claimed
    }

    /** A claimed swipe that no other pointer cancelled settles on release. */
    val settles: Boolean
        get() = claimed && !invalid
}

/**
 * One finger's swipe on the fullscreen tile's title, from where it came down ([from]). Horizontal
 * motion past the slop claims it ([NavigationSwipe]) and drags fullscreen's strip, and the finger's
 * lift settles the strip. After another finger, the strip stops following and settles back.
 */
internal class TitleSwipe(private val from: DesktopPointer, slop: Float) {
    private val swipe = NavigationSwipe(slop)

    val claimed
        get() = swipe.claimed

    /**
     * Follows the touch's fingers: [all] of them, of which [pressed] stay down, until the touch
     * [ended] or was [cancelled]. Returns what the strip does.
     */
    fun move(
        all: List<DesktopPointer>,
        pressed: List<DesktopPointer>,
        ended: Boolean,
        cancelled: Boolean,
    ): TitleSwipeStep {
        // Another finger ends it unsettled (with three, the desktop takes the touch).
        if (pressed.size > 1) swipe.additionalPointer()
        val claimed = swipe.claimed
        // The swipe's finger is in every event until it lifts, which ends the swipe while other
        // fingers may stay down.
        val finger = all.first { it.id == from.id }
        val dx = finger.x - from.x
        val drag = swipe.move(dx, finger.y - from.y) && swipe.settles
        val end =
            when {
                !ended && pressed.any { it.id == from.id } -> null
                !swipe.claimed -> TitleSwipeEnd.LIFT
                swipe.settles && !cancelled -> TitleSwipeEnd.SETTLE
                else -> TitleSwipeEnd.BACK
            }
        return TitleSwipeStep(if (drag) dx else null, if (claimed) 1 else 0, end)
    }
}

/**
 * What a [TitleSwipe] does with fullscreen's strip. [drag] is the finger's horizontal travel, which
 * the strip follows, in [FullscreenStrip.swipe]'s [phase]: 0 when the travel claims the strip, and
 * 1 as it drags the strip. [end] is how the swipe ends, or null while it goes on.
 */
internal data class TitleSwipeStep(val drag: Float?, val phase: Int, val end: TitleSwipeEnd?)

/** How a [TitleSwipe] ends. */
internal enum class TitleSwipeEnd {
    /** It never claimed the strip, which stays as it is. */
    LIFT,

    /** The strip settles at the finger's velocity. */
    SETTLE,

    /** The strip settles back: another finger or a cancel ended the swipe. */
    BACK,
}

/** A swipe needs a deliberate distance: at least 32 dp and twice the touch slop. */
internal fun swipeThreshold(density: Float, slop: Float): Float = maxOf(32f * density, 2f * slop)

/** A release this fast (dp/s) moves to the neighbour from any deliberate distance. */
internal const val TILE_FLING_DP_PER_SECOND = 400f

/**
 * Where a released fullscreen strip settles: +1 to the next tile (dragged left), -1 to the previous
 * one, 0 back. A fling of at least [flingVelocity] past [minDistance] goes the way it was flung;
 * otherwise half the [width] commits. A missing neighbour never commits.
 */
internal fun settleDirection(
    offset: Float,
    velocity: Float,
    width: Float,
    minDistance: Float,
    flingVelocity: Float,
    hasPrevious: Boolean,
    hasNext: Boolean,
): Int {
    if (!offset.isFinite() || !velocity.isFinite() || offset == 0f) return 0
    val toward = if (offset < 0) 1 else -1
    val direction =
        when {
            abs(offset) >= minDistance && abs(velocity) >= flingVelocity ->
                if ((velocity < 0) == (offset < 0)) toward else 0
            abs(offset) >= width / 2 -> toward
            else -> 0
        }
    return direction.takeIf { (it == 1 && hasNext) || (it == -1 && hasPrevious) } ?: 0
}

/** The strip's offset for a drag of [dx]: it never passes a whole tile, and resists at an end. */
internal fun stripOffset(dx: Float, width: Float, hasPrevious: Boolean, hasNext: Boolean): Float =
    when {
        !dx.isFinite() -> 0f
        dx < 0 && !hasNext -> -rubberBand(-dx, width)
        dx > 0 && !hasPrevious -> rubberBand(dx, width)
        else -> dx.coerceIn(-width, width)
    }

/** The drag that [stripOffset] turns into [offset], so a caught strip continues without a jump. */
internal fun stripDrag(offset: Float, width: Float, hasPrevious: Boolean, hasNext: Boolean): Float =
    when {
        offset < 0 && !hasNext -> -unRubberBand(-offset, width)
        offset > 0 && !hasPrevious -> unRubberBand(offset, width)
        else -> offset
    }

/** The inverse of [rubberBand] below its limit. */
internal fun unRubberBand(offset: Float, width: Float): Float {
    val limit = width / 8
    return if (offset >= limit) Float.MAX_VALUE else 4 * limit * offset / (limit - offset)
}

/** A quarter of the drag at first, approaching an eighth of the width. */
internal fun rubberBand(distance: Float, width: Float): Float {
    val limit = width / 8
    return if (limit <= 0f) 0f else limit * distance / (distance + 4 * limit)
}

/** Both edge zones: the left one for the workspace menu and the bottom one for the keyboard. */
internal const val DRAWER_EDGE_DP = 32f
internal const val DRAWER_PEEK_DP = 24f
/** A bottom-edge pull past half this distance opens the soft keyboard. */
internal const val KEYBOARD_PULL_DP = 96f

internal enum class EdgeZone {
    LEFT,
    BOTTOM,
}

/** The edge a finger landed on, in desktop pixels; the menu's left edge wins the corner. */
internal fun edgeZone(
    x: Float,
    y: Float,
    height: Float,
    edge: Float,
    left: Boolean,
    bottom: Boolean,
): EdgeZone? =
    when {
        left && x <= edge -> EdgeZone.LEFT
        bottom && y >= height - edge -> EdgeZone.BOTTOM
        else -> null
    }

/** Motion along the zone's reveal axis first, so one [DrawerGesture] serves both edges. */
internal fun EdgeZone.along(dx: Float, dy: Float): Pair<Float, Float> =
    if (this == EdgeZone.LEFT) dx to dy else -dy to dx

/**
 * Longer than gesture-navigation Back's ~250 ms hold cutoff, shorter than Android's 400 ms minimum
 * long press.
 */
internal const val DRAWER_PEEK_MILLIS = 300L

/** The workspace drawer is at most 320 dp and leaves the right 15% of the desktop visible. */
internal fun drawerWidth(available: Float, density: Float): Float =
    maxOf(1f, minOf(320f * density, .85f * available))

/**
 * One single-pointer drawer touch, in pixels from its down position. A closed drawer claims an edge
 * touch only through [peek] after a still hold; an open drawer claims horizontal-dominant motion to
 * drag closed. Before a claim, other motion or another pointer leaves the touch to its existing
 * owners. After a claim, another pointer hands the touch back so three-finger desktop navigation
 * stays available. Release position alone decides, without velocity or fling; cancellation restores
 * the starting state.
 */
internal class DrawerGesture(
    private val width: Float,
    private val slop: Float,
    private val open: Boolean,
) {
    var claimed = false
        private set

    private var decided = false
    private var base = width
    var reveal = if (open) width else 0f
        private set

    /** A vetoed touch was already taken by the terminal and is never claimed. */
    fun peek(peek: Float, vetoed: Boolean): Boolean {
        if (!open && !decided && !vetoed) {
            claimed = true
            decided = true
            base = minOf(peek, width)
            reveal = base
        }
        return claimed
    }

    /** False once the touch belongs to another owner. */
    fun move(dx: Float, dy: Float, pointers: Int): Boolean {
        if (pointers > 1) {
            decided = true
            claimed = false
            reveal = if (open) width else 0f
        } else if (!decided && dx * dx + dy * dy > slop * slop) {
            decided = true
            claimed = open && abs(dx) > 1.25f * abs(dy)
        }
        if (claimed) reveal = (base + dx).coerceIn(0f, width)
        return claimed || !decided
    }

    /**
     * The drawer's new open state, or null for no change; only a tap on an open drawer's scrim
     * closes it.
     */
    fun release(cancelled: Boolean, tapCloses: Boolean): Boolean? =
        when {
            cancelled -> null
            claimed -> reveal >= width / 2
            open && tapCloses && !decided -> false
            else -> null
        }
}

/**
 * A finger's touch at the desktop's left or bottom edge ([zone]), which may become the drawer's or
 * the keyboard's pull. It came down at [x] and [y], and its [gesture] claims it when a still hold
 * peeks, unless something took the touch first ([veto]).
 */
internal class EdgePull(
    val zone: EdgeZone,
    val gesture: DrawerGesture,
    private val x: Float,
    private val y: Float,
) {
    private var vetoed = false

    /** Marks the touch as taken first, by a grip, a pan mark, or a double tap's selection. */
    fun veto() {
        vetoed = true
    }

    /** Peeks by [distance] after a still hold. Returns whether the edge claims the touch. */
    fun peek(distance: Float): Boolean = gesture.peek(distance, vetoed)

    /**
     * Follows the touch's first finger to [x] and [y], with [pointers] down: none once the touch
     * lifts or is [cancelled]. Returns what the edge does with the touch.
     */
    fun move(x: Float, y: Float, pointers: Int, cancelled: Boolean): EdgeStep {
        val owned = gesture.claimed
        if (pointers == 0)
            return EdgeStep.Lift(gesture.release(cancelled, tapCloses = false), owned)
        val (along, across) = zone.along(x - this.x, y - this.y)
        // Motion past the slop before a peek hands the touch back to the desktop, and so does
        // another finger, which keeps three-finger navigation available.
        if (!gesture.move(along, across, pointers)) return EdgeStep.HandBack(owned)
        return EdgeStep.Follow(gesture.claimed)
    }

    companion object {
        /**
         * Returns the pull for a finger that came down at [x] and [y] on a desktop [width] by
         * [height] pixels, if it landed in an edge: the [left] one while the drawer is closed, or
         * the [bottom] one while the keyboard could open.
         */
        fun at(
            x: Float,
            y: Float,
            width: Float,
            height: Float,
            density: Float,
            slop: Float,
            left: Boolean,
            bottom: Boolean,
        ): EdgePull? {
            val zone = edgeZone(x, y, height, DRAWER_EDGE_DP * density, left, bottom) ?: return null
            val reach =
                if (zone == EdgeZone.LEFT) drawerWidth(width, density)
                else KEYBOARD_PULL_DP * density
            return EdgePull(zone, DrawerGesture(reach, slop, open = false), x, y)
        }
    }
}

/** What an [EdgePull] does with a touch's event. */
internal sealed interface EdgeStep {
    /** The edge keeps watching the touch, and [owns] it once it claimed it. */
    data class Follow(val owns: Boolean) : EdgeStep

    /**
     * Motion before a peek, or another finger, handed the touch back to the desktop. The edge
     * [owned] the touch until then.
     */
    data class HandBack(val owned: Boolean) : EdgeStep

    /**
     * The touch lifted or was cancelled. [open] is the drawer's or the keyboard's new state, or
     * null for no change, and [owned] says whether the touch was the edge's.
     */
    data class Lift(val open: Boolean?, val owned: Boolean) : EdgeStep
}
