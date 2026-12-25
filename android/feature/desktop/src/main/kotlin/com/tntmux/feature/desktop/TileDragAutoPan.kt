package com.tntmux.feature.desktop

import kotlin.math.min

/**
 * Edge-band auto-pan state for one tile-move drag.
 *
 * Pushing the pointer into any viewport edge band pans the camera and dragged tile in lockstep
 * along that axis, ramping quadratically from [MIN_SPEED_DP_PER_SEC] to [MAX_SPEED_DP_PER_SEC]
 * screen dp/s (zoom-invariant). Any edge whose band already contains the drag's starting pointer
 * begins disarmed until the pointer exits that band or pushes [REARM_PUSH_DP] closer to that edge.
 */
internal class TileDragAutoPan(
    startX: Float,
    startY: Float,
    width: Float,
    height: Float,
    private val density: Float,
) {
    private val pushPx = REARM_PUSH_DP * density
    private val horizontal =
        Axis(startX, width, if (width > 0f && density > 0f) bandPx(width) else 0f)
    private val vertical =
        Axis(startY, height, if (height > 0f && density > 0f) bandPx(height) else 0f)
    private var pointerX = startX
    private var pointerY = startY

    /** Horizontal auto-pan speed in screen dp/s (negative pans left, positive pans right). */
    var vx: Float = 0f
        private set

    /** Vertical auto-pan speed in screen dp/s (negative pans up, positive pans down). */
    var vy: Float = 0f
        private set

    /** Updates the pointer position in desktop pixels and returns whether auto-pan is active. */
    fun updatePointer(x: Float, y: Float, width: Float, height: Float): Boolean {
        pointerX = x
        pointerY = y
        return refresh(width, height)
    }

    /** Recomputes auto-pan velocity against the live viewport size and returns whether active. */
    fun refresh(width: Float, height: Float): Boolean {
        if (!(width > 0f && height > 0f && density > 0f)) {
            vx = 0f
            vy = 0f
            return false
        }
        vx = horizontal.speed(pointerX, width, bandPx(width), pushPx)
        vy = vertical.speed(pointerY, height, bandPx(height), pushPx)
        return vx != 0f || vy != 0f
    }

    /** Horizontal world-dp delta for [dtSeconds] at [zoom]. */
    fun worldDx(dtSeconds: Float, zoom: Float): Float = worldDelta(vx, dtSeconds, zoom)

    /** Vertical world-dp delta for [dtSeconds] at [zoom]. */
    fun worldDy(dtSeconds: Float, zoom: Float): Float = worldDelta(vy, dtSeconds, zoom)

    private fun bandPx(length: Float): Float = min(EDGE_BAND_DP * density, length / 3f)

    private fun worldDelta(speedDpPerSec: Float, dtSeconds: Float, zoom: Float): Float {
        if (
            speedDpPerSec == 0f ||
                !dtSeconds.isFinite() ||
                dtSeconds <= 0f ||
                !zoom.isFinite() ||
                zoom <= 0f
        )
            return 0f
        return speedDpPerSec * min(dtSeconds, MAX_DT_SECONDS) / zoom
    }

    private class Axis(start: Float, length: Float, band: Float) {
        private var disarmedMin: Float? = if (band > 0f && start < band) start else null
        private var disarmedMax: Float? = if (band > 0f && start > length - band) start else null

        fun speed(coord: Float, length: Float, band: Float, pushPx: Float): Float {
            disarmedMin?.let { anchor ->
                if (coord >= band || coord <= anchor - pushPx) disarmedMin = null
            }
            disarmedMax?.let { anchor ->
                if (coord <= length - band || coord >= anchor + pushPx) disarmedMax = null
            }
            return when {
                coord < band -> if (disarmedMin != null) 0f else -rampSpeed((band - coord) / band)
                coord > length - band ->
                    if (disarmedMax != null) 0f else rampSpeed((coord - (length - band)) / band)
                else -> 0f
            }
        }
    }

    internal companion object {
        const val EDGE_BAND_DP = 48f
        const val MIN_SPEED_DP_PER_SEC = 60f
        const val MAX_SPEED_DP_PER_SEC = 480f
        const val REARM_PUSH_DP = 4f
        const val MAX_DT_SECONDS = 0.05f

        private fun rampSpeed(fraction: Float): Float {
            val t = fraction.coerceIn(0f, 1f)
            return MIN_SPEED_DP_PER_SEC + (MAX_SPEED_DP_PER_SEC - MIN_SPEED_DP_PER_SEC) * t * t
        }
    }
}
