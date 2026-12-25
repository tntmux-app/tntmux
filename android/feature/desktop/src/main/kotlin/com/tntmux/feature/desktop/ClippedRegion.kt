package com.tntmux.feature.desktop

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.TileRect
import kotlin.math.roundToInt

/** The actual measured/placed rectangle, in screen pixels rather than world dp. */
internal data class PixelRect(val left: Int, val top: Int, val width: Int, val height: Int)

internal fun TileRect.desktopPixels(camera: DesktopViewport, density: Float) =
    PixelRect(
        ((x - camera.x) * camera.zoom * density).roundToInt(),
        ((y - camera.y) * camera.zoom * density).roundToInt(),
        (width * camera.zoom * density).roundToInt().coerceIn(1, 32766),
        (height * camera.zoom * density).roundToInt().coerceIn(1, 32766),
    )

internal enum class ClipEdge(val labelId: Int) {
    LEFT(R.string.desktop_edge_left),
    TOP(R.string.desktop_edge_above),
    RIGHT(R.string.desktop_edge_right),
    BOTTOM(R.string.desktop_edge_below),
}

internal data class ClippedRegion(val edges: List<ClipEdge>, val offscreen: Boolean)

/** Null means nothing to indicate, including an unmeasured viewport or absent focus. */
internal fun clippedRegion(rect: PixelRect?, width: Int, height: Int): ClippedRegion? {
    if (rect == null || width <= 0 || height <= 0) return null
    val right = rect.left.toLong() + rect.width
    val bottom = rect.top.toLong() + rect.height
    val edges = buildList {
        if (rect.left < 0) add(ClipEdge.LEFT)
        if (rect.top < 0) add(ClipEdge.TOP)
        if (right > width) add(ClipEdge.RIGHT)
        if (bottom > height) add(ClipEdge.BOTTOM)
    }
    if (edges.isEmpty()) return null
    return ClippedRegion(
        edges,
        right <= 0 || bottom <= 0 || rect.left >= width || rect.top >= height,
    )
}

/** Normalized coordinates keep the same outward chevron on each edge. */
internal data class ClipMark(
    val tipX: Float,
    val tipY: Float,
    val wingAX: Float,
    val wingAY: Float,
    val wingBX: Float,
    val wingBY: Float,
)

internal fun ClipEdge.mark() =
    when (this) {
        ClipEdge.LEFT -> ClipMark(0f, .5f, 1f, 0f, 1f, 1f)
        ClipEdge.TOP -> ClipMark(.5f, 0f, 0f, 1f, 1f, 1f)
        ClipEdge.RIGHT -> ClipMark(1f, .5f, 0f, 0f, 0f, 1f)
        ClipEdge.BOTTOM -> ClipMark(.5f, 1f, 0f, 0f, 1f, 0f)
    }
