package com.tntmux.core.model

import kotlin.math.min
import kotlinx.serialization.Serializable

/** Logical dp units. Neither these rectangles nor the camera define a remote grid. */
@Serializable
data class TileRect(
    val x: Float = 0f,
    val y: Float = 0f,
    val width: Float = 640f,
    val height: Float = 480f,
) {
    init {
        require(x.isFinite() && y.isFinite() && width.isFinite() && height.isFinite())
        require(kotlin.math.abs(x) <= 1_000_000f && kotlin.math.abs(y) <= 1_000_000f)
        require(width in 160f..100_000f && height in 120f..100_000f)
    }

    val right
        get() = x + width

    val bottom
        get() = y + height

    fun moved(dx: Float, dy: Float) =
        copy(
            x = (x + dx).coerceIn(-1_000_000f, 1_000_000f),
            y = (y + dy).coerceIn(-1_000_000f, 1_000_000f),
        )

    fun resized(dx: Float, dy: Float) =
        copy(
            width = (width + dx).coerceIn(160f, 100_000f),
            height = (height + dy).coerceIn(120f, 100_000f),
        )
}

@Serializable
data class DesktopViewport(val x: Float = 0f, val y: Float = 0f, val zoom: Float = 1f) {
    init {
        require(x.isFinite() && y.isFinite() && zoom.isFinite() && zoom in 0.05f..8f)
    }

    /** Keep the world point beneath the previous centroid beneath the new centroid. */
    fun transformed(
        panX: Float,
        panY: Float,
        centerX: Float,
        centerY: Float,
        scale: Float,
    ): DesktopViewport {
        require(listOf(panX, panY, centerX, centerY, scale).all { it.isFinite() } && scale > 0f)
        val nextZoom = (zoom * scale).coerceIn(0.05f, 8f)
        return DesktopViewport(
            x + (centerX - panX) / zoom - centerX / nextZoom,
            y + (centerY - panY) / zoom - centerY / nextZoom,
            nextZoom,
        )
    }

    companion object {
        fun fit(rects: List<TileRect>, width: Float, height: Float): DesktopViewport {
            if (rects.isEmpty() || width <= 0f || height <= 0f) return DesktopViewport()
            val left = rects.minOf { it.x }
            val top = rects.minOf { it.y }
            val right = rects.maxOf { it.right }
            val bottom = rects.maxOf { it.bottom }
            val zoom = min(width / (right - left), height / (bottom - top)).coerceIn(0.05f, 8f)
            return DesktopViewport(left, top, zoom)
        }
    }
}

/**
 * Places each tile without bounds by its index on the desktop before any reordering or removal
 * changes that index.
 */
fun SavedCollection.withTileBounds(): SavedCollection =
    copy(
        tiles =
            tiles.mapIndexed { index, tile ->
                if (tile.bounds != null) tile
                else tile.copy(bounds = TileRect(index * 32f, index * 32f))
            },
    )

fun SavedCollection.raised(tileId: String): SavedCollection {
    val placed = withTileBounds()
    val tile = placed.tiles.first { it.id == tileId }
    return placed.copy(
        tiles = placed.tiles.filterNot { it.id == tileId } + tile,
        focusedTileId = tileId,
        fullscreenTileId = fullscreenTileId?.takeIf { it == tileId },
    )
}
