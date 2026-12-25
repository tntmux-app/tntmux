package com.tntmux.feature.desktop

import com.tntmux.core.workspace.NavigationRequest
import com.tntmux.core.workspace.WorkspaceCommands
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sign
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Runs one navigation at a time for the desktop. A request while another navigation saves is
 * dropped, and swipes stay off until the save finishes. Main thread.
 */
internal class StripNavigation(
    private val owner: WorkspaceCommands,
    private val scope: CoroutineScope,
) {
    var pending = false
        private set

    fun go(request: NavigationRequest?): Deferred<Boolean>? {
        if (request == null || pending) return null
        pending = true
        return owner.navigate(request).also { saving ->
            scope.launch {
                try {
                    saving.await()
                } finally {
                    pending = false
                }
            }
        }
    }
}

/**
 * The fullscreen strip on the desktop: the [anchor] tile sits at [offset], with its neighbors a
 * whole [width] on either side. A drag moves the strip with the finger and resists at an end, and a
 * release settles it by [animation], a spring that doesn't bounce. A committed swipe saves the
 * neighbor as fullscreen at release, so focus and the keyboard move during the slide. The strip
 * lands on the neighbor only once both the slide and the save have finished, so the frame never
 * jumps back. A refused or failed save slides back. Every change to [anchor], [offset], or
 * [revealed] calls [changed]. Main thread.
 */
internal class FullscreenStrip(
    anchor: String,
    private val scope: CoroutineScope,
    private val minDistance: Float,
    private val flingVelocity: Float,
    private val current: () -> String?,
    private val neighbour: (String, Int) -> String?,
    private val commit: (String, Int) -> Deferred<Boolean>?,
    private val changed: () -> Unit,
    private val animation: suspend (Float, Float, Float, (Float) -> Unit) -> Unit,
) {
    var anchor = anchor
        private set

    var offset = 0f
        private set

    /** The neighbour shown beside the anchor: -1 previous, +1 next, 0 none. */
    var revealed = 0
        private set

    /** The strip's width in pixels, from the latest layout. */
    var width = 0f
    private var base = 0f
    private var settling: Job? = null
    /** A committed neighbour and its direction, until the strip lands on it. */
    private var landing: Pair<String, Int>? = null

    /**
     * The saved fullscreen tile changed elsewhere (Connections, three fingers): show it at rest.
     */
    fun follow(tileId: String) {
        if (tileId != anchor && settling?.isActive != true) rebase(tileId, 0f)
    }

    /**
     * A swipe's [value] by phase: 0 claims a drag, 1 drags, 2 releases at a velocity, 3 cancels.
     */
    fun swipe(value: Float, phase: Int) {
        when (phase) {
            0 -> claim(value)
            1 -> move(base + value)
            2 ->
                settle(
                    settleDirection(
                        offset,
                        value,
                        width,
                        minDistance,
                        flingVelocity,
                        neighbour(anchor, -1) != null,
                        neighbour(anchor, 1) != null,
                    ),
                    value,
                )
            else -> settle(0)
        }
    }

    /** TalkBack's Previous/Next tile: the same move as a committed release. */
    fun step(direction: Int) {
        if (settling?.isActive != true) settle(direction)
    }

    private fun claim(value: Float) {
        settling?.cancel()
        // A save that already landed moves the strip onto its tile before the finger takes it.
        landing?.let { (target, direction) ->
            if (current() == target) rebase(target, offset + direction * width) else landing = null
        }
        // At rest the strip starts under the finger; caught mid-settle it continues from where it
        // is, undoing an end's
        // resistance so it is not applied twice.
        base =
            if (offset == 0f) 0f
            else
                stripDrag(
                    offset,
                    width,
                    neighbour(anchor, -1) != null,
                    neighbour(anchor, 1) != null,
                ) - value
        move(base + value)
    }

    private fun move(dx: Float) {
        offset = stripOffset(dx, width, neighbour(anchor, -1) != null, neighbour(anchor, 1) != null)
        val side = -sign(offset).toInt()
        if (side != 0) revealed = side
        changed()
    }

    private fun settle(direction: Int, velocity: Float = 0f) {
        settling?.cancel()
        val target = if (direction == 0) null else neighbour(anchor, direction)
        val saving = target?.let { commit(anchor, direction) }
        if (saving != null) {
            revealed = direction
            landing = target to direction
        }
        settling = scope.launch {
            // The finger's speed carries into a committed slide; the strip never passes a whole
            // tile.
            if (saving != null) slide(-direction * width, velocity)
            if (saving?.await() == true) rebase(target!!, 0f)
            else {
                slide(0f, 0f)
                rebase(anchor, 0f)
            }
            // Anything saved meanwhile elsewhere wins once the strip is at rest.
            current()?.let { if (it != anchor) rebase(it, 0f) }
        }
    }

    private suspend fun slide(goal: Float, velocity: Float) =
        animation(offset, goal, velocity) {
            offset = it.coerceIn(-width, width)
            changed()
        }

    private fun rebase(target: String, at: Float) {
        anchor = target
        offset = at
        revealed = 0
        landing = null
        changed()
    }

    fun cancel() {
        settling?.cancel()
    }
}

/**
 * Where an unbouncing spring (Compose's spring() with StiffnessMediumLow: critically damped, unit
 * mass) from [from] toward [to] at [velocity] per second is [seconds] later: (position, velocity).
 */
internal fun stripSpring(
    from: Float,
    to: Float,
    velocity: Float,
    seconds: Float,
): Pair<Float, Float> {
    val omega = sqrt(STRIP_STIFFNESS)
    val d = from - to
    val decay = exp(-omega * seconds)
    val position = to + (d + (velocity + omega * d) * seconds) * decay
    val speed = (velocity - omega * (velocity + omega * d) * seconds) * decay
    return position to speed
}

/** Compose's `Spring.StiffnessMediumLow`. */
private const val STRIP_STIFFNESS = 400f

/** Compose's spring visibility threshold for a Float, in pixels. */
internal const val STRIP_REST = 0.01f

/**
 * Whether a slide [offset] pixels from its goal at [speed] pixels a second has come to rest: within
 * Compose's threshold and all but still (under a pixel a second), so it ends about when Compose's
 * spring would, and never while passing its goal.
 */
internal fun stripRests(offset: Float, speed: Float): Boolean =
    abs(offset) < STRIP_REST && abs(speed) < 1f
