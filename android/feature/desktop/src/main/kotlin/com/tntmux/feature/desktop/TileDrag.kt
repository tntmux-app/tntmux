package com.tntmux.feature.desktop

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.workspace.TileGridResize

/**
 * A tile's drag by its focused title, which moves it, or by its grip, which [resize]s it. It keeps
 * the [tile] as it started, the camera's [zoom] then, and the finger's move so far in dp. A move
 * snaps to the desktop's and the other tiles' edges ([snap]). A resize in cells, unless the tile
 * [scale]s its text, fits whole cells of the terminal it started from ([metrics]).
 */
internal class TileDrag(
    val tile: SavedTile,
    val resize: Boolean,
    val edit: Long,
    private val zoom: Float,
    val metrics: WindowRenderMetrics?,
    val scale: Boolean,
    private val snap: DesktopMoveSnap?,
) {
    private var dx = 0f
    private var dy = 0f

    /** The grid that the last resize in cells fits, which its save asks for. */
    var result: TileGridResize? = null
        private set

    /**
     * Moves the drag by a finger's [dx] and [dy] in pixels at [density]. Returns where the tile
     * shows now, and the tile that a resize previews.
     */
    fun move(
        dx: Float,
        dy: Float,
        density: Float,
        viewport: DesktopViewport,
        snapX: Boolean,
        snapY: Boolean,
    ): TileDragPreview {
        val start = tile.bounds!!
        if (resize) {
            this.dx += dx / density / zoom
            this.dy += dy / density / zoom
        } else {
            this.dx =
                (start.x + this.dx + dx / density / zoom).coerceIn(
                    -TILE_COORD_LIMIT,
                    TILE_COORD_LIMIT,
                ) - start.x
            this.dy =
                (start.y + this.dy + dy / density / zoom).coerceIn(
                    -TILE_COORD_LIMIT,
                    TILE_COORD_LIMIT,
                ) - start.y
        }
        val requested =
            if (resize) start.resized(this.dx, this.dy) else start.moved(this.dx, this.dy)
        val result =
            metrics
                ?.takeIf { resize && !scale }
                ?.let { gridResize(start, requested, it, density * zoom) }
        this.result = result
        val bounds = result?.bounds ?: snap?.snap(requested, viewport, snapX, snapY) ?: requested
        return TileDragPreview(
            bounds,
            if (!resize) null
            else
                tile.copy(
                    bounds = bounds,
                    grid = result?.grid ?: tile.grid,
                    textSize = result?.let { TileTextSize(it.fontDp, it.grid) },
                ),
        )
    }

    /**
     * Advances a move drag and [camera] in lockstep by ([worldDx], [worldDy]) world dp, clamping
     * both to [TileRect]'s coordinate bounds so the tile stays under the pointer without diverging
     * from the camera. Returns null when neither axis moved.
     */
    fun autoPan(
        worldDx: Float,
        worldDy: Float,
        camera: DesktopViewport,
        snapX: Boolean,
        snapY: Boolean,
    ): TileAutoPanStep? {
        if (resize) return null
        val start = tile.bounds!!
        val rawX = start.x + this.dx
        val rawY = start.y + this.dy
        val nextX = (rawX + worldDx).coerceIn(-TILE_COORD_LIMIT, TILE_COORD_LIMIT)
        val nextY = (rawY + worldDy).coerceIn(-TILE_COORD_LIMIT, TILE_COORD_LIMIT)
        val appliedDx = nextX - rawX
        val appliedDy = nextY - rawY
        if (appliedDx == 0f && appliedDy == 0f) return null
        this.dx = nextX - start.x
        this.dy = nextY - start.y
        val nextCamera = DesktopViewport(camera.x + appliedDx, camera.y + appliedDy, camera.zoom)
        val requested = start.moved(this.dx, this.dy)
        val bounds = snap?.snap(requested, nextCamera, snapX, snapY) ?: requested
        return TileAutoPanStep(bounds, nextCamera)
    }

    /**
     * Whether every active auto-pan direction ([worldDx], [worldDy]) is already pinned against
     * [TileRect]'s ±1,000,000 dp limit, as opposed to a zero or sub-ULP step.
     */
    fun autoPanPinned(worldDx: Float, worldDy: Float): Boolean {
        if (resize) return true
        if (worldDx == 0f && worldDy == 0f) return false
        val start = tile.bounds!!
        return axisPinned(worldDx, start.x + this.dx) && axisPinned(worldDy, start.y + this.dy)
    }

    private fun axisPinned(delta: Float, coord: Float): Boolean =
        delta == 0f ||
            (delta > 0f && coord >= TILE_COORD_LIMIT) ||
            (delta < 0f && coord <= -TILE_COORD_LIMIT)

    private companion object {
        const val TILE_COORD_LIMIT = 1_000_000f
    }
}

/** Where a dragged tile shows ([bounds]), and the [tile] that a resize previews. */
internal data class TileDragPreview(val bounds: TileRect, val tile: SavedTile?)

/** One lockstep auto-pan step: the tile's updated [bounds] and the desktop's updated [camera]. */
internal data class TileAutoPanStep(val bounds: TileRect, val camera: DesktopViewport)
