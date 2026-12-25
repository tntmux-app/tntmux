package com.tntmux.feature.desktop

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.TileRect
import kotlin.math.abs

/** One instance per move gesture. All inputs/outputs are logical desktop dp, not pixels. */
internal class DesktopMoveSnap(
    private val viewportWidthDp: Float,
    private val viewportHeightDp: Float,
    private val otherTiles: List<TileRect>,
) {
    init {
        require(viewportWidthDp.isFinite() && viewportWidthDp > 0f)
        require(viewportHeightDp.isFinite() && viewportHeightDp > 0f)
    }

    private val horizontal = Axis()
    private val vertical = Axis()

    /**
     * Pass raw pointer-derived bounds, never the previous snapped result. Resizing is separate.
     * Setting [snapX] or [snapY] false releases that axis so edge auto-pan never fights a latch.
     */
    fun snap(
        requested: TileRect,
        viewport: DesktopViewport,
        snapX: Boolean,
        snapY: Boolean,
    ): TileRect {
        if (!snapX && !snapY) {
            horizontal.release(requested.x)
            vertical.release(requested.y)
            return requested
        }
        val capture = CAPTURE_DP / viewport.zoom
        val release = RELEASE_DP / viewport.zoom
        val rearm = REARM_DP / viewport.zoom
        // Evaluate perpendicular proximity using a still-held latch so drifting inside the
        // sticky release zone on one axis never drops a flush alignment on the other axis.
        val effectiveX = if (snapX) horizontal.activeOr(requested.x, release) else requested.x
        val effectiveY = if (snapY) vertical.activeOr(requested.y, release) else requested.y
        val effectiveRight = effectiveX + requested.width
        val effectiveBottom = effectiveY + requested.height
        val xs =
            if (snapX) {
                ArrayList<Float>(2 + otherTiles.size * 4).apply {
                    add(viewport.x)
                    add(viewport.x + viewportWidthDp / viewport.zoom - requested.width)
                }
            } else null
        val ys =
            if (snapY) {
                ArrayList<Float>(2 + otherTiles.size * 4).apply {
                    add(viewport.y)
                    add(viewport.y + viewportHeightDp / viewport.zoom - requested.height)
                }
            } else null
        for (other in otherTiles) {
            if (
                xs != null &&
                    effectiveBottom >= other.y - capture &&
                    effectiveY <= other.bottom + capture
            ) {
                xs.add(other.x)
                xs.add(other.right)
                xs.add(other.x - requested.width)
                xs.add(other.right - requested.width)
            }
            if (
                ys != null &&
                    effectiveRight >= other.x - capture &&
                    effectiveX <= other.right + capture
            ) {
                ys.add(other.y)
                ys.add(other.bottom)
                ys.add(other.y - requested.height)
                ys.add(other.bottom - requested.height)
            }
        }
        return requested.copy(
            x =
                if (xs != null) horizontal.snap(requested.x, xs, capture, release, rearm)
                else horizontal.release(requested.x),
            y =
                if (ys != null) vertical.snap(requested.y, ys, capture, release, rearm)
                else vertical.release(requested.y),
        )
    }

    private class Axis {
        private var latched: Float? = null
        private val escaped = mutableSetOf<Float>()

        fun activeOr(raw: Float, release: Float): Float {
            val target = latched ?: return raw
            return if (abs(raw - target) <= release) target else raw
        }

        fun release(raw: Float): Float {
            latched = null
            escaped.clear()
            return raw
        }

        fun snap(
            raw: Float,
            candidates: List<Float>,
            capture: Float,
            release: Float,
            rearm: Float,
        ): Float {
            // Re-arm an escaped alignment once the user drags well away from it so returning later
            // in the same gesture snaps cleanly again, while small nudges near the edge stay free.
            escaped.removeAll { abs(raw - it) > rearm }
            latched?.let { target ->
                if (target in candidates && abs(raw - target) <= release) return target
                if (abs(raw - target) <= rearm) escaped.add(target)
                latched = null
            }
            val target =
                candidates
                    .asSequence()
                    .filter {
                        it in -1_000_000f..1_000_000f && it !in escaped && abs(raw - it) <= capture
                    }
                    .minWithOrNull(compareBy<Float> { abs(raw - it) }.thenBy { it })
            latched = target
            return target ?: raw
        }
    }

    private companion object {
        const val CAPTURE_DP = 12f
        const val RELEASE_DP = 28f
        const val REARM_DP = 44f
    }
}
