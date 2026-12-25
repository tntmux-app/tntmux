package com.tntmux.feature.desktop

import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedWindowSizing
import com.tntmux.core.workspace.NeighbourPresentation
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TileSizingContext
import com.tntmux.core.workspace.fullscreenPresentationSet

/** Fraction of the visible desktop viewport area (`0f..1f`) covered by [tile]. */
internal fun viewportAreaFraction(tile: PixelRect, viewportWidth: Int, viewportHeight: Int): Float {
    if (viewportWidth <= 0 || viewportHeight <= 0) return 0f
    val viewportArea = viewportWidth.toLong() * viewportHeight.toLong()
    val w = viewportWidth.toLong()
    val h = viewportHeight.toLong()
    val left = tile.left.toLong().coerceIn(0L, w)
    val top = tile.top.toLong().coerceIn(0L, h)
    val right = (tile.left.toLong() + tile.width.toLong()).coerceIn(left, w)
    val bottom = (tile.top.toLong() + tile.height.toLong()).coerceIn(top, h)
    val shownArea = (right - left) * (bottom - top)
    return (shownArea.toFloat() / viewportArea.toFloat()).coerceIn(0f, 1f)
}

/** Holds the tokens that keep visible tiles and fullscreen neighbors presenting output. */
internal class DesktopPresentation(
    private val density: Float,
    private val measure: (Float) -> Pair<Float, Float>,
    private val wholePixelFont: (Float) -> Float,
) {
    private class Presenting(val controller: TerminalController, val token: Any)

    private val screens = HashMap<String, Presenting>()
    private val neighbours = HashMap<String, Presenting>()

    /**
     * Applies any active fullscreen fit and updates every tile's multi-client sizing context BEFORE
     * [show] reveals tiles, preventing stale-context pins on reveal and double resizes when
     * entering fullscreen.
     */
    fun prepareSizing(
        saved: SavedCollection,
        layout: DesktopLayout,
        controllers: Map<String, TerminalController?>,
        scales: Map<String, Float>,
        wholePixelRows: Boolean,
        freezeFit: Boolean,
        windowSizing: SavedWindowSizing,
    ) {
        val fullscreen = layout.tiles.firstOrNull { it.tile.id == layout.fullscreen }
        if (fullscreen != null && !freezeFit) {
            val viewport = fullscreen.content
            if (viewport.width > 0 && viewport.height > 0) {
                val fit =
                    saved
                        .fullscreenFits(
                            scales,
                            viewport.width,
                            viewport.height,
                            density,
                            measure,
                            snap = if (wholePixelRows) wholePixelFont else { size -> size },
                        )[fullscreen.tile.id]
                if (fit != null) controllers[fullscreen.tile.id]?.presentGrid(fit)
            }
        }
        val laidOutById = layout.tiles.associateBy { it.tile.id }
        for (tile in saved.tiles) {
            val controller = controllers[tile.id] ?: continue
            val tileLayout = laidOutById[tile.id]
            // Fullscreen swipe neighbors must never pin to their desktop grid while revealed by
            // a partial swipe.
            val fraction =
                if (
                    tileLayout != null &&
                        tileLayout.exposed &&
                        (layout.fullscreen == null || tile.id == layout.fullscreen)
                ) {
                    viewportAreaFraction(tileLayout.rect, layout.width, layout.height)
                } else 0f
            controller.updateSizingContext(
                TileSizingContext(
                    policy = windowSizing,
                    focused = tile.id == saved.focusedTileId,
                    fullscreen = tile.id == layout.fullscreen,
                    viewportAreaFraction = fraction,
                ),
            )
        }
    }

    /** Applies visibility before the scene reads the tile, since this can suspend output. */
    fun show(id: String, controller: TerminalController, partial: Boolean) {
        present(screens, id, controller) { Any() }
        controller.setPartiallyExposed(partial)
    }

    /** Drops hidden screens and keeps fullscreen swipe neighbors presenting output. */
    fun finish(
        visible: Set<String>,
        saved: SavedCollection,
        controllers: Map<String, TerminalController?>,
    ) {
        for (id in screens.keys.filter { it !in visible || controllers[it] == null }) {
            unpresent(screens, id)
        }
        val set = saved.fullscreenPresentationSet()
        for (id in set) {
            val controller = controllers[id]
            if (controller == null) {
                unpresent(neighbours, id)
                continue
            }
            present(neighbours, id, controller) { NeighbourPresentation() }
        }
        for (id in neighbours.keys - set) unpresent(neighbours, id)
    }

    fun hideAll() {
        for (id in screens.keys.toList()) unpresent(screens, id)
        for (id in neighbours.keys.toList()) unpresent(neighbours, id)
    }

    private fun present(
        presenting: MutableMap<String, Presenting>,
        id: String,
        controller: TerminalController,
        token: () -> Any,
    ) {
        if (presenting[id]?.controller === controller) return
        unpresent(presenting, id)
        val next = Presenting(controller, token())
        presenting[id] = next
        controller.showPresentation(next.token)
    }

    private fun unpresent(presenting: MutableMap<String, Presenting>, id: String) {
        presenting.remove(id)?.let { it.controller.hidePresentation(it.token) }
    }
}
