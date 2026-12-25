package com.tntmux.feature.desktop

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.FakeTerminalEngine
import com.tntmux.core.testing.host
import com.tntmux.core.testing.snapshot
import com.tntmux.core.workspace.TerminalPane
import com.tntmux.core.workspace.TerminalWindowFrame
import com.tntmux.core.workspace.fullscreenNeighbour
import com.tntmux.core.workspace.grid
import com.tntmux.terminal.gl.TerminalGlPreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The desktop's layout (docs/rendering.md, "The GL desktop"): tiles under the camera and panes at
 * their cells.
 */
class DesktopLayoutTest {
    private fun tile(id: String, bounds: TileRect, window: ULong) =
        SavedTile(
            id,
            host().id,
            host().connectionFingerprint(),
            42u,
            SessionTargetIdentity(1u, 2u, 3u),
            windowId = window,
            grid = TerminalGrid(80, 24),
            bounds = bounds,
        )

    private val saved =
        SavedCollection(
            tiles =
                listOf(
                    tile("a", TileRect(0f, 0f, 400f, 300f), 1u),
                    tile("b", TileRect(100f, 100f, 400f, 300f), 2u),
                    tile("c", TileRect(5000f, 5000f, 200f, 200f), 3u),
                ),
            focusedTileId = "b",
            viewport = DesktopViewport(10f, 20f, 0.5f),
        )

    @Test
    fun tilesLieUnderTheCameraLowestFirstWithTheirBarsAndExposure() {
        val layout = desktopLayout(saved, 800, 600, density = 2f)
        assertEquals(DesktopViewport(10f, 20f, 0.5f), layout.camera)
        assertEquals(listOf("a", "b", "c"), layout.tiles.map { it.tile.id })
        assertEquals(
            "drawing order is each tile's layer",
            listOf(0, 1, 2),
            layout.tiles.map { it.index },
        )
        assertEquals(
            listOf(
                PixelRect(-10, -20, 400, 300),
                PixelRect(90, 80, 400, 300),
                PixelRect(4990, 4980, 200, 200),
            ),
            layout.tiles.map { it.rect },
        )
        assertEquals(
            "a tile off the desktop isn't exposed",
            listOf(true, true, false),
            layout.tiles.map { it.exposed },
        )
        assertEquals(
            "one covered or cut by the desktop's edge is partly",
            listOf(true, false, false),
            layout.tiles.map { it.partial },
        )
        assertEquals(listOf(false, true, false), layout.tiles.map { it.focused })
        val b = layout.tiles[1]
        assertEquals("a 32 dp bar in whole pixels, then scaled with the tile", 32, b.bar)
        assertEquals(0.5f, b.chromeScale, 0f)
        assertEquals("terminals go below it", PixelRect(90, 112, 400, 268), b.content)
        assertNull(layout.fullscreen)
    }

    @Test
    fun fullscreenShowsItsTileAloneOverTheDesktopWithAFullSizeBar() {
        val layout = desktopLayout(saved.copy(fullscreenTileId = "b"), 800, 600, density = 2f)
        assertEquals("b", layout.fullscreen)
        val only = layout.tiles.single()
        assertEquals("b", only.tile.id)
        assertEquals(PixelRect(0, 0, 800, 600), only.rect)
        assertEquals(64, only.bar)
        assertEquals(1f, only.chromeScale, 0f)
        assertTrue(only.exposed)
        assertFalse(only.partial)
    }

    @Test
    fun fullscreensStripShowsItsAnchorAtItsOffsetAndTheNeighbourItRevealsBesideIt() {
        // The swipe order follows the page (a, b, c).
        val fullscreen = saved.copy(fullscreenTileId = "b")
        assertEquals("b", fullscreen.fullscreenNeighbour("a", 1))
        assertEquals("c", fullscreen.fullscreenNeighbour("b", 1))
        val moving =
            desktopLayout(fullscreen, 800, 600, density = 2f, strip = DesktopStrip("b", 1, -100f))
        assertEquals("b", moving.fullscreen)
        assertEquals(listOf("b", "c"), moving.tiles.map { it.tile.id })
        assertEquals(
            listOf(PixelRect(-100, 0, 800, 600), PixelRect(700, 0, 800, 600)),
            moving.tiles.map { it.rect },
        )
        assertEquals("both draw and run", listOf(true, true), moving.tiles.map { it.exposed })
        assertEquals(listOf(64, 64), moving.tiles.map { it.bar })
        // Toward the previous tile; and a strip still sliding from the tile it left, whose save
        // already landed on b.
        assertEquals(
            listOf(PixelRect(250, 0, 800, 600), PixelRect(-550, 0, 800, 600)),
            desktopLayout(fullscreen, 800, 600, density = 2f, strip = DesktopStrip("b", -1, 250.4f))
                .tiles
                .map { it.rect },
        )
        val leaving =
            desktopLayout(fullscreen, 800, 600, density = 2f, strip = DesktopStrip("a", 1, -300f))
        assertEquals(
            listOf("a" to PixelRect(-300, 0, 800, 600), "b" to PixelRect(500, 0, 800, 600)),
            leaving.tiles.map { it.tile.id to it.rect },
        )
        // At rest it shows the saved tile alone, whatever its anchor; an anchor the page lost gives
        // way to the saved tile.
        assertEquals(
            listOf("b" to PixelRect(0, 0, 800, 600)),
            desktopLayout(fullscreen, 800, 600, density = 2f, strip = DesktopStrip("a", 0, 0f))
                .tiles
                .map { it.tile.id to it.rect },
        )
        assertEquals(
            listOf("b" to PixelRect(0, 0, 800, 600)),
            desktopLayout(
                    fullscreen,
                    800,
                    600,
                    density = 2f,
                    strip = DesktopStrip("gone", 1, -300f),
                )
                .tiles
                .map { it.tile.id to it.rect },
        )
    }

    @Test
    fun aMovingOrCommittedCameraShowsTheDesktopAndReachesWhatItMayShow() {
        val fullscreen = saved.copy(fullscreenTileId = "b")
        val committed =
            desktopLayout(fullscreen, 800, 600, density = 2f, preview = DesktopViewport(0f, 0f, 1f))
        assertNull(
            "the desktop, not fullscreen, while a camera awaits its save",
            committed.fullscreen,
        )
        assertEquals(DesktopViewport(0f, 0f, 1f), committed.camera)
        assertEquals(PixelRect(0, 0, 800, 600), committed.area)
        assertEquals(
            listOf(PixelRect(0, 0, 800, 600), PixelRect(200, 200, 800, 600)),
            committed.tiles.take(2).map { it.rect },
        )
        // A gesture's reach: tiles there are exposed, and the layout's area is it; partial exposure
        // stays the desktop's.
        val reach = PixelRect(-800, -600, 6000, 6000)
        val moving = desktopLayout(fullscreen, 800, 600, density = 2f, reach = reach)
        assertNull(moving.fullscreen)
        assertEquals(DesktopViewport(10f, 20f, 0.5f), moving.camera)
        assertEquals(reach, moving.area)
        assertEquals(
            "c, off the desktop, within reach",
            listOf(true, true, true),
            moving.tiles.map { it.exposed },
        )
        assertEquals(listOf(true, false, false), moving.tiles.map { it.partial })
        assertEquals(
            "beyond reach, not",
            listOf(true, true, false),
            desktopLayout(saved, 800, 600, 2f, reach = PixelRect(-800, -600, 2400, 1800))
                .tiles
                .map { it.exposed },
        )
    }

    @Test
    fun aPreviewDrawsTheLayoutWhereTheLiveCameraShowsIt() {
        val camera = DesktopViewport(10f, 20f, 0.5f)
        val live = DesktopViewport(20f, 20f, 1f)
        // Twice the size, and a world point at x lands at (x - 20) × 1 × 2: a settled pixel p at 2p
        // - 20.
        assertEquals(TerminalGlPreview(2f, -20f, 0f), cameraMovePreview(camera, live, 2f))
        assertEquals(TerminalGlPreview.NONE, cameraMovePreview(camera, camera, 2f))
        assertEquals(
            "what it shows, in the settled pixels",
            PixelRect(10, 0, 400, 300),
            previewedArea(camera, live, 800, 600, 2f),
        )
        assertEquals(
            "the whole pixels holding a fractional view",
            PixelRect(-1, 0, 801, 600),
            previewedArea(camera, DesktopViewport(9.5f, 20f, 0.5f), 800, 600, 2f),
        )
        assertEquals(
            "no move shows the desktop",
            PixelRect(0, 0, 800, 600),
            previewedArea(camera, camera, 800, 600, 2f),
        )
        val desktop = PixelRect(0, 0, 800, 600)
        assertTrue(desktop.holds(PixelRect(10, 0, 400, 300)))
        assertFalse(desktop.holds(PixelRect(-1, 0, 10, 10)))
        assertFalse(desktop.holds(PixelRect(700, 500, 101, 10)))
        assertEquals(PixelRect(-5, 0, 805, 610), desktop.span(PixelRect(-5, 590, 10, 20)))
    }

    @Test
    fun aDesktopWithoutACameraFitsItsTiles() {
        val unfitted = saved.copy(viewport = null)
        val layout = desktopLayout(unfitted, 800, 600, density = 2f)
        assertEquals(
            DesktopViewport.fit(unfitted.tiles.map { it.bounds!! }, 400f, 300f),
            layout.camera,
        )
        assertEquals(
            "an empty desktop fits nothing",
            emptyList<DesktopTileLayout>(),
            desktopLayout(unfitted.copy(tiles = emptyList(), focusedTileId = null), 800, 600, 2f)
                .tiles,
        )
    }

    @Test
    fun panesTakeTheirCellsAtOneFittedOrAnchoredTextSize() {
        val pane = snapshot().windows.single().panes.single()
        val engine = FakeTerminalEngine()
        val frame =
            TerminalWindowFrame(
                2u,
                TerminalGrid(81, 24),
                listOf(
                    TerminalPane(
                        pane.copy(id = 7u, x = 0u, y = 0u, width = 40u, height = 24u),
                        engine,
                    ),
                    TerminalPane(
                        pane.copy(id = 8u, x = 41u, y = 0u, width = 40u, height = 24u),
                        engine,
                    ),
                    TerminalPane(
                        pane.copy(
                            id = 9u,
                            x = 0u,
                            y = 0u,
                            width = 10u,
                            height = 10u,
                            visible = false,
                        ),
                        engine,
                    ),
                ),
            )
        // Cells half as wide as their text is high.
        val measure = { size: Float -> size / 2 to size }
        val content = PixelRect(10, 50, 405, 240)
        val fitted = desktopPanes(frame, content, anchored = null, measure)
        assertEquals("the grid's fit", 10f, fitted.fontPixels, 0.01f)
        assertEquals(
            "hidden panes have no place",
            listOf(7uL, 8uL),
            fitted.panes.map { it.pane.snapshot.id },
        )
        assertEquals(
            "each pane at its cells",
            listOf(10 to 50, 215 to 50),
            fitted.panes.map { it.left to it.top },
        )
        assertEquals(listOf(200 to 240, 200 to 240), fitted.panes.map { it.width to it.height })
        assertEquals(
            "an anchored size within 1% of the fit takes the fit",
            fitted.fontPixels,
            desktopPanes(frame, content, anchored = 10.05f, measure).fontPixels,
            0f,
        )
        assertEquals(
            "fullscreen never squeezes text even within anchor-fit slack",
            10.05f,
            desktopPanes(frame, content, 10.05f, measure, allowAnchorFitSlack = false).fontPixels,
            0f,
        )
        // Hold the old remote grid through repeated viewport changes, then deliver the refit.
        // Font/cells and split-pane input origins remain fixed while the old rows are clipped.
        for (height in listOf(120, 180, 60, 240, 360)) {
            val viewport = content.copy(height = height)
            val pending = desktopPanes(frame, viewport, 10f, measure, allowAnchorFitSlack = false)
            assertEquals(10f, pending.fontPixels, 0f)
            assertEquals(5f to 10f, pending.cellWidth to pending.cellHeight)
            assertEquals(listOf(10 to 50, 215 to 50), pending.panes.map { it.left to it.top })
            assertEquals(minOf(240, height), pending.panes.first().height)
            val rows = height / 10
            val arrived =
                frame.copy(
                    grid = TerminalGrid(81, rows),
                    panes =
                        frame.panes.map {
                            it.copy(snapshot = it.snapshot.copy(height = rows.toUShort()))
                        },
                )
            val settled = desktopPanes(arrived, viewport, 10f, measure, allowAnchorFitSlack = false)
            assertEquals(pending.fontPixels, settled.fontPixels, 0f)
            assertEquals(
                pending.cellWidth to pending.cellHeight,
                settled.cellWidth to settled.cellHeight,
            )
        }
        val anchored = desktopPanes(frame, content, anchored = 12f, measure)
        assertEquals("a larger anchored size stays", 12f, anchored.fontPixels, 0f)
        assertEquals(
            "its panes keep within the content",
            listOf(240 to 240, 240 to 240),
            anchored.panes.map { it.width to it.height },
        )
        assertEquals(6f to 12f, anchored.cellWidth to anchored.cellHeight)
        assertEquals(
            "so does a smaller one",
            8f,
            desktopPanes(frame, content, anchored = 8f, measure).fontPixels,
            0f,
        )
        assertEquals(
            "snapped (whole-pixel rows)",
            12f,
            desktopPanes(frame, content, anchored = 12.7f, measure) { kotlin.math.floor(it) }
                .fontPixels,
            0f,
        )
        // A pan moves every pane by whole cells, clamped to what the content cuts off (81 by 24
        // cells of 6 by 12 px,
        // 486 by 288 px in 405 by 240: 14 columns and 4 rows over), and their sizes may reach that
        // far.
        val panned = desktopPanes(frame, content, anchored = 12f, measure, pan = GridPan(100, 3))
        assertEquals(GridPan(14, 4), panned.area.limit)
        assertEquals(GridPan(14, 3), panned.pan)
        assertEquals(listOf(-74 to 14, 172 to 14), panned.panes.map { it.left to it.top })
        assertEquals(listOf(240 to 276, 240 to 276), panned.panes.map { it.width to it.height })
        assertEquals(
            "unpanned, as before",
            anchored.panes,
            desktopPanes(frame, content, anchored = 12f, measure, GridPan.NONE).panes,
        )
    }
}
