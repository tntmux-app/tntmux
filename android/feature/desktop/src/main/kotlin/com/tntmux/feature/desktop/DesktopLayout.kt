package com.tntmux.feature.desktop

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.workspace.TerminalPane
import com.tntmux.core.workspace.TerminalWindowFrame
import com.tntmux.core.workspace.fitGridFont
import com.tntmux.core.workspace.grid
import com.tntmux.core.workspace.stripSlot
import com.tntmux.core.workspace.stripTiles
import com.tntmux.terminal.gl.TerminalGlPreview
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * A tile as the desktop draws it (docs/rendering.md, "The GL desktop"), in the desktop's pixels.
 * [index] is its place in drawing order (its GL layer), [bar] is its title bar's height, and
 * [chromeScale] is the scale its chrome draws at.
 */
internal data class DesktopTileLayout(
    val tile: SavedTile,
    val index: Int,
    val rect: PixelRect,
    val bar: Int,
    val chromeScale: Float,
    val focused: Boolean,
    val exposed: Boolean,
    val partial: Boolean,
) {
    /** Below the title bar: where its terminals go. */
    val content: PixelRect
        get() =
            PixelRect(rect.left, rect.top + bar, rect.width, (rect.height - bar).coerceAtLeast(0))
}

/**
 * The desktop under its [camera], [width] by [height] pixels: its tiles lowest first, or the
 * [fullscreen] one alone. [area] is the part of the camera's pixels it draws: the desktop, and
 * further while a gesture moves the camera.
 */
internal data class DesktopLayout(
    val viewportSaved: Boolean,
    val camera: DesktopViewport,
    val fullscreen: String?,
    val tiles: List<DesktopTileLayout>,
    val width: Int,
    val height: Int,
    val area: PixelRect,
    val baseCamera: DesktopViewport = camera,
)

/**
 * The fullscreen strip as it moves ([FullscreenStrip]): its [anchor] at [offset] pixels, and the
 * neighbour it [revealed].
 */
internal data class DesktopStrip(val anchor: String, val revealed: Int, val offset: Float)

/**
 * Lays out [saved], with its tiles placed ([SavedCollection.withTileBounds]), on a desktop [width]
 * by [height] pixels, under the [preview] camera when one is committed and not yet saved. While a
 * gesture moves the camera, the layout [reach]es as far as it may show, in the camera's pixels.
 * Tiles there are exposed, so they draw and their output runs, and the desktop shows instead of
 * fullscreen. Fullscreen shows the [strip]'s anchor at its offset, and the neighbor it reveals a
 * whole width beside it.
 */
internal fun desktopLayout(
    saved: SavedCollection,
    width: Int,
    height: Int,
    density: Float,
    preview: DesktopViewport? = null,
    reach: PixelRect? = null,
    fitted: SavedCollection = saved,
    strip: DesktopStrip? = null,
    transientCamera: DesktopViewport? = null,
): DesktopLayout {
    val desktopTiles = saved.tiles
    val fullscreen = saved.fullscreenTileId?.takeUnless { preview != null || reach != null }
    // A desktop without a camera fits [fitted]'s tiles: where they are saved, not where a drag
    // shows them. A transient camera (such as keyboard cursor reveal) applies only on the desktop
    // without exiting fullscreen.
    val baseCamera =
        preview
            ?: saved.viewport
            ?: DesktopViewport.fit(
                fitted.tiles.map { it.bounds!! },
                width / density,
                height / density,
            )
    val camera = if (fullscreen == null) transientCamera ?: baseCamera else baseCamera
    // Fullscreen shows its tile over the whole desktop, and while the strip moves, the neighbor it
    // reveals beside it.
    // The other neighbors stay live off screen.
    // A moving strip (on an anchor the desktop still has), else the saved tile alone, at rest.
    val moving = strip?.takeIf {
        it.revealed != 0 && desktopTiles.any { tile -> tile.id == it.anchor }
    }
    val revealed = moving?.revealed ?: 0
    val anchor = moving?.anchor ?: fullscreen
    val shown =
        if (fullscreen == null) desktopTiles
        else saved.stripTiles(anchor!!, revealed).map { id -> desktopTiles.first { it.id == id } }
    val rects = shown.map { tile ->
        if (fullscreen == null) tile.bounds!!.desktopPixels(camera, density)
        else
            PixelRect(
                (saved.stripSlot(anchor!!, revealed, tile.id) * width + (moving?.offset ?: 0f))
                    .roundToInt(),
                0,
                width,
                height,
            )
    }
    val area = reach ?: PixelRect(0, 0, width, height)
    val onDesktop =
        if (fullscreen != null) rects.indices.toSet() else exposedTileIndices(rects, width, height)
    val exposed =
        if (reach == null) onDesktop
        else
            exposedTileIndices(
                rects.map { it.copy(left = it.left - area.left, top = it.top - area.top) },
                area.width,
                area.height,
            )
    // Partly exposed on the desktop itself: a tile that only a gesture reveals doesn't count.
    val partial =
        if (fullscreen != null) emptySet()
        else partiallyExposedTileIndices(rects, width, height, onDesktop)
    val scale = titleBarScale(camera.zoom, fullscreen != null)
    // The title bar is 32 dp in whole pixels, then scaled.
    val bar = ((TITLE_BAR_DP * density).roundToInt() * scale).roundToInt()
    return DesktopLayout(
        saved.viewport != null,
        camera,
        fullscreen,
        shown.mapIndexed { index, tile ->
            DesktopTileLayout(
                tile,
                index,
                rects[index],
                bar,
                scale,
                tile.id == saved.focusedTileId,
                index in exposed,
                index in partial,
            )
        },
        width,
        height,
        area,
        baseCamera,
    )
}

/**
 * What a desktop [width] by [height] pixels shows under the [live] camera, in the pixels of the
 * [camera] it is laid out for (the whole pixels holding it): the rect a [TerminalGlPreview] of the
 * one as the other draws there.
 */
internal fun previewedArea(
    camera: DesktopViewport,
    live: DesktopViewport,
    width: Int,
    height: Int,
    density: Float,
): PixelRect {
    val scale = camera.zoom / live.zoom
    val x = (live.x - camera.x) * camera.zoom * density
    val y = (live.y - camera.y) * camera.zoom * density
    val left = floor(x).toInt()
    val top = floor(y).toInt()
    return PixelRect(
        left,
        top,
        ceil(x + width * scale).toInt() - left,
        ceil(y + height * scale).toInt() - top,
    )
}

/** Returns how a desktop laid out for [camera] draws as the [live] camera shows it. */
internal fun cameraMovePreview(camera: DesktopViewport, live: DesktopViewport, density: Float) =
    TerminalGlPreview(
        live.zoom / camera.zoom,
        (camera.x - live.x) * live.zoom * density,
        (camera.y - live.y) * live.zoom * density,
    )

/** Where this and [other] overlap, if they do. */
internal fun PixelRect.cut(other: PixelRect): PixelRect? {
    val l = maxOf(left, other.left)
    val t = maxOf(top, other.top)
    val r = minOf(left + width, other.left + other.width)
    val b = minOf(top + height, other.top + other.height)
    return if (r > l && b > t) PixelRect(l, t, r - l, b - t) else null
}

/** A pane of a tile's window at its place on the desktop, in pixels. */
internal data class DesktopPaneLayout(
    val pane: TerminalPane,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
)

/**
 * A window's panes at one text size ([fontPixels], with cells [cellWidth] by [cellHeight]).
 * [rendered] is the text size before any snap, which a resize measures. [area] is how far the grid
 * can pan in its content area, and [pan] is how far it has panned.
 */
internal data class DesktopPanes(
    val fontPixels: Float,
    val cellWidth: Float,
    val cellHeight: Float,
    val panes: List<DesktopPaneLayout>,
    val rendered: Float,
    val pan: GridPan,
    val area: GridPanArea,
)

/**
 * Lays out [frame]'s visible panes in [content] at one text size. The size is the tile's [anchored]
 * size when it has one, or else the size that fits the window's grid ([measure] gives a size's
 * cell). An anchored size just over the fit, at most [ANCHOR_FIT_SLACK] times the fit, takes the
 * fit instead while [allowAnchorFitSlack] is true. Fullscreen turns that off, so a pending grid can
 * never squeeze its intended text. The size is then [snap]ped, to whole-pixel rows when that
 * setting is on. Each pane sits at its cells, less the grid's [pan], which is clamped to what the
 * content area cuts off. Each pane's size stays within the content area.
 */
internal fun desktopPanes(
    frame: TerminalWindowFrame,
    content: PixelRect,
    anchored: Float?,
    measure: (Float) -> Pair<Float, Float>,
    pan: GridPan = GridPan.NONE,
    allowAnchorFitSlack: Boolean = true,
    snap: (Float) -> Float = { it },
): DesktopPanes {
    val fit = fitGridFont(frame.grid, content.width, content.height, measure)
    val rendered =
        anchored?.coerceIn(0.01f, 1024f)?.let {
            if (allowAnchorFitSlack && it > fit && it <= fit * ANCHOR_FIT_SLACK) fit else it
        } ?: fit
    val drawn = snap(rendered)
    val (cellWidth, cellHeight) = measure(drawn)
    val area =
        gridPanArea(
            frame.grid.columns,
            frame.grid.rows,
            cellWidth,
            cellHeight,
            content.width,
            content.height,
        )
    val shown = pan.clamp(area.limit)
    val (panX, panY) = panPixels(shown, cellWidth, cellHeight)
    val panes =
        frame.panes
            .filter { it.snapshot.visible }
            .map { pane ->
                val p = pane.snapshot
                DesktopPaneLayout(
                    pane,
                    content.left + (p.x.toInt() * cellWidth).roundToInt() - panX,
                    content.top + (p.y.toInt() * cellHeight).roundToInt() - panY,
                    ceil(p.width.toInt() * cellWidth)
                        .toInt()
                        .coerceIn(1, (content.width + panX).coerceAtLeast(1)),
                    ceil(p.height.toInt() * cellHeight)
                        .toInt()
                        .coerceIn(1, (content.height + panY).coerceAtLeast(1)),
                )
            }
    return DesktopPanes(drawn, cellWidth, cellHeight, panes, rendered, shown, area)
}

/** Whether the point ([x], [y]) lies within this rect. */
internal fun PixelRect.contains(x: Float, y: Float) =
    x >= left && x < left + width && y >= top && y < top + height

/** Whether [other] lies wholly within this rect. */
internal fun PixelRect.holds(other: PixelRect) =
    other.left >= left &&
        other.top >= top &&
        other.left + other.width <= left + width &&
        other.top + other.height <= top + height

/** The smallest rect holding this one and [other]. */
internal fun PixelRect.span(other: PixelRect): PixelRect {
    val l = minOf(left, other.left)
    val t = minOf(top, other.top)
    return PixelRect(
        l,
        t,
        maxOf(left + width, other.left + other.width) - l,
        maxOf(top + height, other.top + other.height) - t,
    )
}
