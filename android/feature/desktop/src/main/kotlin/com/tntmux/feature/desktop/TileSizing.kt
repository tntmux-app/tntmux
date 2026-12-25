package com.tntmux.feature.desktop

import com.tntmux.core.connections.TmuxClientSize
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.withTileBounds
import com.tntmux.core.workspace.TileGridResize
import com.tntmux.core.workspace.fitGridFont
import com.tntmux.core.workspace.fontDp
import com.tntmux.core.workspace.fullscreenPresentationSet
import com.tntmux.core.workspace.grid
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Actual fractional renderer geometry, captured once when a resize handle starts. */
data class WindowRenderMetrics(
    val grid: TerminalGrid,
    val fontPixels: Float,
    val cellWidth: Float,
    val cellHeight: Float,
    val viewportWidth: Int,
    val viewportHeight: Int,
)

/** Fit the actual content viewport, removing old letterboxing; snap bounds to complete cells. */
internal fun gridResize(
    start: TileRect,
    next: TileRect,
    metrics: WindowRenderMetrics,
    screenScale: Float,
): TileGridResize {
    val before = start.desktopPixels(DesktopViewport(), screenScale)
    val after = next.desktopPixels(DesktopViewport(), screenScale)
    fun axis(
        requested: Int,
        viewport: Int,
        chrome: Int,
        cell: Float,
        currentCells: Int,
        minimum: Float,
        limit: Int,
    ): Pair<Float, Int> {
        val low = (minimum * screenScale).roundToInt().coerceIn(1, 32766)
        val high = (100_000f * screenScale).roundToInt().coerceIn(1, 32766)
        val fewest = ceil((low - chrome) / cell).toInt().coerceIn(2, limit)
        val most = floor((high - chrome) / cell).toInt().coerceIn(fewest, limit)
        val remainder = viewport - currentCells * cell
        // Preserve an already fitted grid's subpixel remainder, not genuine letterboxing.
        val rounding = if (remainder >= 0f && remainder < 1f) remainder else 0f
        val cells = ((requested - chrome - rounding) / cell).roundToInt().coerceIn(fewest, most)
        // Pixel rounding may leave less than one physical pixel; never clip a last cell.
        // At incompatible minimum-tile/grid/font limits, retain the existing safety bounds.
        val pixels = (chrome + ceil(cells * cell).toInt()).coerceIn(low, high)
        return (pixels / screenScale).coerceIn(minimum, 100_000f) to cells
    }
    val (width, columns) =
        axis(
            after.width,
            metrics.viewportWidth,
            before.width - metrics.viewportWidth,
            metrics.cellWidth,
            metrics.grid.columns,
            160f,
            512,
        )
    val (height, rows) =
        axis(
            after.height,
            metrics.viewportHeight,
            before.height - metrics.viewportHeight,
            metrics.cellHeight,
            metrics.grid.rows,
            120f,
            256,
        )
    return TileGridResize(
        next.copy(width = width, height = height),
        TerminalGrid(columns, rows),
        metrics.fontPixels / screenScale,
    )
}

/**
 * Bounds showing exactly [grid] at the current text size, snapped like a handle drag (within its
 * limits).
 */
internal fun cellsResize(
    start: TileRect,
    grid: TerminalGrid,
    metrics: WindowRenderMetrics,
    screenScale: Float,
): TileGridResize {
    val before = start.desktopPixels(DesktopViewport(), screenScale)
    val width = before.width - metrics.viewportWidth + grid.columns * metrics.cellWidth
    val height = before.height - metrics.viewportHeight + grid.rows * metrics.cellHeight
    // A client smaller than the smallest tile gets the fewest whole cells that fill it.
    return gridResize(
        start,
        start.copy(
            width = (width / screenScale).coerceIn(160f, 100_000f),
            height = (height / screenScale).coerceIn(120f, 100_000f),
        ),
        metrics,
        screenScale,
    )
}

/** [cellsResize] from the tile's render metrics, or null while they still describe another grid. */
internal fun shownResize(
    start: TileRect,
    target: TerminalGrid,
    shown: WindowRenderMetrics?,
    grid: TerminalGrid,
    screenScale: Float,
): TileGridResize? =
    shown?.takeIf { it.grid == grid }?.let { cellsResize(start, target, it, screenScale) }

/**
 * Double-tapping a grip steps one tile through the other clients' sizes in the order of the listing
 * that started the cycle, wrapping; another tile, a changed set of clients, or a manual resize
 * starts over. Only a match that applied moves on, and sizes are each client's latest.
 */
internal class ClientSizeCycle {
    private var tile: String? = null
    private var order: List<String> = emptyList()
    private var next = 0

    /** The next client's size and its position, or null when there is no other client. */
    fun peek(tileId: String, clients: List<TmuxClientSize>): Pair<TmuxClientSize, Int>? {
        if (clients.isEmpty()) {
            forget()
            return null
        }
        if (tileId != tile || order.toSet() != clients.map { it.name }.toSet()) {
            tile = tileId
            order = clients.map { it.name }
            next = 0
        }
        return clients.first { it.name == order[next] } to next
    }

    /**
     * The peeked size was applied: the next double-tap moves on (a reset meanwhile stays reset).
     */
    fun advance() {
        if (order.isNotEmpty()) next = (next + 1) % order.size
    }

    fun forget() {
        tile = null
        order = emptyList()
        next = 0
    }
}

/** Whether a grip may resize now: in scale mode any time, else a Live, settled terminal. */
internal fun resizeAdmitted(
    scale: Boolean,
    live: Boolean,
    gridPending: Boolean,
    paneEditing: Boolean,
    switching: Boolean,
): Boolean = !switching && (scale || (live && !gridPending && !paneEditing))

internal const val TITLE_BAR_DP = 32f

/**
 * The title bar's scale on a desktop at camera [zoom]: it scales with its tile, so the content area
 * keeps its zoom-1 shape and anchored text fits it at every zoom; a fixed bar clipped the bottom
 * rows when zoomed out and left a gap when zoomed in. Fullscreen shows it at its own 32 dp.
 */
internal fun titleBarScale(zoom: Float, fullscreen: Boolean): Float = if (fullscreen) 1f else zoom

/**
 * The text size this tile shows on the desktop at camera zoom 1: its anchor, else its saved grid
 * fitted to its bounds.
 */
internal fun SavedTile.zoomOneFontPixels(
    density: Float,
    measure: (Float) -> Pair<Float, Float>,
): Float? =
    fontDp()?.times(density)
        ?: grid?.let { saved ->
            val rect = bounds!!
            fitGridFont(
                saved,
                (rect.width * density).toInt(),
                ((rect.height - TITLE_BAR_DP) * density).toInt(),
                measure,
            )
        }

/** Intended fullscreen text, independent of whichever remote grid has arrived so far. */
internal fun SavedTile.fullscreenFontPixels(
    scale: Float,
    density: Float,
    measure: (Float) -> Pair<Float, Float>,
): Float? = zoomOneFontPixels(density, measure)?.let { (it * scale).coerceIn(0.01f, 1024f) }

/**
 * Real fullscreen: the whole cells of [fontPixels] text that fit the viewport, within tmux's window
 * limits.
 */
internal fun fullscreenGrid(
    fontPixels: Float,
    width: Int,
    height: Int,
    measure: (Float) -> Pair<Float, Float>,
): TerminalGrid {
    val (cellWidth, cellHeight) = measure(fontPixels)
    return TerminalGrid(
        floor(width / cellWidth).toInt().coerceIn(2, 512),
        floor(height / cellHeight).toInt().coerceIn(2, 256),
    )
}

/**
 * The fit of every tile in the fullscreen presentation set for a [width]×[height] viewport: each at
 * its own zoom-1 text size times its pinch scale in [scales] (none is 1), so a swipe lands on a
 * tile already sized as fullscreen last showed it.
 */
internal fun SavedCollection.fullscreenFits(
    scales: Map<String, Float>,
    width: Int,
    height: Int,
    density: Float,
    measure: (Float) -> Pair<Float, Float>,
    snap: (Float) -> Float = { it },
): Map<String, TerminalGrid> {
    val placed = withTileBounds()
    return fullscreenPresentationSet()
        .mapNotNull { id ->
            val font =
                placed.tiles
                    .first { it.id == id }
                    .fullscreenFontPixels(scales[id] ?: 1f, density, measure)
                    ?: return@mapNotNull null
            id to fullscreenGrid(snap(font), width, height, measure)
        }
        .toMap()
}
