package com.tntmux.feature.desktop

import com.tntmux.core.model.CollectionCodec
import com.tntmux.core.model.CollectionDocument
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.host
import com.tntmux.core.testing.wide
import com.tntmux.core.workspace.TileGridResize
import com.tntmux.core.workspace.fontDp
import com.tntmux.core.workspace.grid
import com.tntmux.core.workspace.withGridIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TileSizingTest {
    private val start = TileRect(20f, 40f, 480f, 272f)
    private val metrics = WindowRenderMetrics(TerminalGrid(80, 24), 24f, 12f, 20f, 960, 480)

    @Test
    fun theTitleBarScalesWithTheDesktopZoomButNotInFullscreen() {
        assertEquals(0.5f, titleBarScale(0.5f, fullscreen = false), 0f)
        assertEquals(2f, titleBarScale(2f, fullscreen = false), 0f)
        assertEquals(1f, titleBarScale(0.5f, fullscreen = true), 0f)
    }

    @Test
    fun handleAxesChangeIndependentlyAndKeepLogicalTextSizeAndPlacement() {
        assertEquals(
            TileGridResize(start, metrics.grid, 12f),
            gridResize(start, start, metrics, 2f),
        )
        assertEquals(
            TileGridResize(start.resized(60f, 0f), TerminalGrid(90, 24), 12f),
            gridResize(start, start.resized(60f, 0f), metrics, 2f),
        )
        assertEquals(
            TileGridResize(start.resized(0f, 100f), TerminalGrid(80, 34), 12f),
            gridResize(start, start.resized(0f, 100f), metrics, 2f),
        )
        assertEquals(
            TerminalGrid(70, 14),
            gridResize(start, start.resized(-60f, -100f), metrics, 2f).grid,
        )
        // Doubled screen density/camera and cell geometry represent exactly the same logical
        // resize.
        assertEquals(
            gridResize(start, start.resized(60f, 100f), metrics, 2f),
            gridResize(
                start,
                start.resized(60f, 100f),
                metrics.copy(
                    fontPixels = 48f,
                    cellWidth = 24f,
                    cellHeight = 40f,
                    viewportWidth = 1920,
                    viewportHeight = 960,
                ),
                4f,
            ),
        )
        assertEquals(
            TileGridResize(start, metrics.grid, 12f),
            gridResize(start, start.resized(1f, 1f), metrics, 2f),
        )
        assertEquals(
            start.resized(6f, 10f),
            gridResize(start, start.resized(4f, 6f), metrics, 2f).bounds,
        )
    }

    @Test
    fun aHorizontalHandleDragAddsTwentyColumnsAtUnitScale() {
        val bounds = TileRect(width = 480f, height = 320f)
        val measured = WindowRenderMetrics(TerminalGrid(80, 24), 12f, 6f, 12f, 480, 288)
        val resized = gridResize(bounds, bounds.resized(120f, 0f), measured, 1f)

        assertEquals(TileGridResize(bounds.copy(width = 600f), TerminalGrid(100, 24), 12f), resized)
    }

    @Test
    fun handleGridLimitsDoNotChangeTextSizeOrLetBoundsClampsDistortTheDelta() {
        assertEquals(
            TerminalGrid(512, 256),
            gridResize(start, start.resized(100_000f, 100_000f), metrics, 2f).grid,
        )
        val minimum = gridResize(start, start.resized(-100_000f, -100_000f), metrics, 2f)
        assertEquals(TerminalGrid(27, 9), minimum.grid)
        assertEquals(start.copy(width = 162f, height = 122f), minimum.bounds)
        val clamped = start.copy(width = 160f, height = 120f)
        assertEquals(
            minimum,
            gridResize(
                clamped,
                clamped.resized(-10f, -10f),
                metrics.copy(viewportWidth = 320, viewportHeight = 176),
                2f,
            ),
        )
        assertEquals(
            12f,
            gridResize(start, start.resized(100_000f, -100_000f), metrics, 2f).fontDp,
            0f,
        )
    }

    @Test
    fun letterboxedAndClippedGridsSnapToTheWholeViewportInsteadOfRetainingUnusedColumnsOrRows() {
        // 80x24 occupies only 960x480 of the 1280x896 content area.
        val letterbox = start.copy(width = 640f, height = 480f)
        val measured = metrics.copy(viewportWidth = 1280, viewportHeight = 896)
        val result = gridResize(letterbox, letterbox.resized(60f, 20f), measured, 2f)
        assertEquals(TerminalGrid(117, 47), result.grid)
        assertEquals(TileRect(20f, 40f, 702f, 502f), result.bounds)
        assertEquals(12f, result.fontDp, 0f)
        // A previously clipped grid needs the same fit, independent of its old column/row count.
        assertEquals(
            result,
            gridResize(
                letterbox,
                letterbox.resized(60f, 20f),
                measured.copy(grid = TerminalGrid(300, 200)),
                2f,
            ),
        )
        val nextMetrics =
            measured.copy(grid = result.grid, viewportWidth = 1404, viewportHeight = 940)
        assertEquals(
            result,
            gridResize(result.bounds, result.bounds.resized(1f, 1f), nextMetrics, 2f),
        )
    }

    @Test
    fun fractionalCellsLeaveLessThanOnePixelAndRespectGridAndLayoutLimits() {
        val scale = 1.375f
        val before = start.desktopPixels(DesktopViewport(), scale)
        val fractional =
            metrics.copy(
                fontPixels = 13.25f,
                cellWidth = 7.125f,
                cellHeight = 13.75f,
                viewportWidth = before.width,
                viewportHeight = before.height - 44,
            )
        val resized = gridResize(start, start.resized(21f, -17f), fractional, scale)
        val pixels = resized.bounds.desktopPixels(DesktopViewport(), scale)
        assertTrue(pixels.width - resized.grid.columns * fractional.cellWidth in 0f..0.999f)
        assertTrue(pixels.height - 44 - resized.grid.rows * fractional.cellHeight in 0f..0.999f)
        assertEquals(13.25f / scale, resized.fontDp, 0f)
        assertEquals(
            resized,
            gridResize(
                resized.bounds,
                resized.bounds,
                fractional.copy(
                    grid = resized.grid,
                    viewportWidth = pixels.width,
                    viewportHeight = pixels.height - 44,
                ),
                scale,
            ),
        )
        val large =
            gridResize(
                start,
                start.resized(100_000f, 100_000f),
                metrics.copy(cellWidth = 100f, cellHeight = 100f),
                2f,
            )
        assertEquals(TerminalGrid(327, 256), large.grid)
        assertEquals(16350f, large.bounds.width, 0f)
        val small =
            gridResize(
                start,
                start.resized(-100_000f, -100_000f),
                metrics.copy(cellWidth = 200f, cellHeight = 200f),
                2f,
            )
        assertEquals(TerminalGrid(2, 2), small.grid)
        assertEquals(TileRect(20f, 40f, 200f, 232f), small.bounds)
        // Existing safe bounds win when even the maximum/minimum grid cannot fill a valid tile.
        val tiny = gridResize(start, start, metrics.copy(cellWidth = .01f, cellHeight = .01f), 2f)
        assertEquals(TerminalGrid(512, 256), tiny.grid)
        assertEquals(TileRect(20f, 40f, 160f, 120f), tiny.bounds)
        val huge =
            gridResize(start, start, metrics.copy(cellWidth = 20000f, cellHeight = 20000f), 2f)
        assertEquals(TerminalGrid(2, 2), huge.grid)
        assertEquals(16383f, huge.bounds.width, 0f)
    }

    @Test
    fun zoomedOutHorizontalResizesDoNotAccumulateRowsFromPixelRounding() {
        val scale = .4f
        val initial = TileRect(20f, 40f, 480f, 170f)
        var bounds = initial
        var rendered = WindowRenderMetrics(TerminalGrid(295, 27), 2f, .65f, 1.3f, 192, 36)
        repeat(20) {
            for (dx in listOf(10f, -10f)) {
                val next = gridResize(bounds, bounds.resized(dx, 0f), rendered, scale)
                assertEquals(27, next.grid.rows)
                assertEquals(170f, next.bounds.height, 0f)
                val pixels = next.bounds.desktopPixels(DesktopViewport(), scale)
                bounds = next.bounds
                rendered =
                    rendered.copy(
                        grid = next.grid,
                        viewportWidth = pixels.width,
                        viewportHeight = pixels.height - 32,
                    )
                assertEquals(next, gridResize(bounds, bounds, rendered, scale))
            }
        }
        assertEquals(initial, bounds)
        assertEquals(TerminalGrid(295, 27), rendered.grid)
    }

    @Test
    fun gridPinchKeepsLegacyFitButScalesAnchoredFontAndPreservesBounds() {
        val legacy =
            SavedTile(
                "a",
                host().id,
                host().connectionFingerprint(),
                42u,
                SessionTargetIdentity(1u, 2u, 3u),
                grid = metrics.grid,
                bounds = start,
            )
        assertNull(legacy.withGridIntent(TerminalGrid(40, 12)).fontDp())
        val anchored = legacy.copy(textSize = TileTextSize(12f, metrics.grid))
        val enlarged = anchored.withGridIntent(TerminalGrid(40, 12))
        assertEquals(start, enlarged.bounds)
        assertEquals(24f, enlarged.fontDp()!!, 0f)
        assertEquals(anchored, enlarged.withGridIntent(metrics.grid))
        assertEquals(anchored, anchored.withGridIntent(metrics.grid))
        assertEquals(6f, anchored.withGridIntent(TerminalGrid(160, 24)).fontDp()!!, 0f)
        assertEquals(6f, anchored.withGridIntent(TerminalGrid(80, 48)).fontDp()!!, 0f)
    }

    @Test
    fun roundedNonProportionalPinchesAndSerializationNeverAccumulateFontDrift() {
        val anchored =
            SavedTile(
                "a",
                host().id,
                host().connectionFingerprint(),
                42u,
                SessionTargetIdentity(1u, 2u, 3u),
                grid = metrics.grid,
                bounds = start,
                textSize = TileTextSize(12f, metrics.grid),
            )
        var tile = anchored
        repeat(20) {
            for (grid in
                listOf(
                    TerminalGrid(79, 24),
                    TerminalGrid(80, 24),
                    TerminalGrid(79, 25),
                    TerminalGrid(81, 23),
                    TerminalGrid(80, 24),
                )) {
                tile = tile.withGridIntent(grid)
                tile =
                    CollectionDocument.decode(
                            CollectionCodec.encode(SavedCollection(tiles = listOf(tile))),
                        )
                        .layout
                        .tiles
                        .single()
                assertEquals(anchored.textSize, tile.textSize)
                assertEquals(12f * minOf(80f / grid.columns, 24f / grid.rows), tile.fontDp()!!, 0f)
            }
        }
        assertEquals(anchored, tile)
        assertEquals(12f, tile.fontDp()!!, 0f)
    }

    @Test
    fun fullscreenFitsWholeCellsOfTheTilesOwnZoomOneTextSize() {
        val measure: (Float) -> Pair<Float, Float> = { it * .6f to it * 1.25f }
        val tile =
            SavedTile(
                "a",
                host().id,
                host().connectionFingerprint(),
                1u,
                SessionTargetIdentity(1u, 2u, 3u),
                2u,
                grid = TerminalGrid(80, 24),
                bounds = TileRect(0f, 0f, 480f, TITLE_BAR_DP + 300f),
            )
        // Unanchored: the saved grid fitted to the bounds less the title bar, at zoom 1 (2x
        // density).
        assertEquals(20f, tile.zoomOneFontPixels(2f, measure)!!, .01f)
        // An anchored text size wins, at the saved grid.
        assertEquals(
            20f,
            tile
                .copy(textSize = TileTextSize(10f, TerminalGrid(80, 24)))
                .zoomOneFontPixels(2f, measure)!!,
            0f,
        )
        assertEquals(
            10f,
            tile
                .copy(textSize = TileTextSize(10f, TerminalGrid(40, 24)))
                .zoomOneFontPixels(2f, measure)!!,
            0f,
        )
        // A legacy record without a grid has nothing to fit yet.
        assertNull(tile.copy(grid = null).zoomOneFontPixels(2f, measure))
        // Whole cells only, within tmux's window limits.
        assertEquals(TerminalGrid(80, 24), fullscreenGrid(20f, 960, 600, measure))
        assertEquals(TerminalGrid(83, 27), fullscreenGrid(20f, 1000, 699, measure))
        assertEquals(TerminalGrid(2, 2), fullscreenGrid(20f, 10, 10, measure))
        assertEquals(TerminalGrid(512, 256), fullscreenGrid(.01f, 100_000, 100_000, measure))
        // Each at its own zoom-1 text size times its own pinch (one swiped back to shows its pinch
        // again); far tiles and tiles with nothing to fit get none.
        val wide = tile.copy(id = "b", bounds = TileRect(500f, 0f, 960f, TITLE_BAR_DP + 600f))
        val saved =
            SavedCollection(
                tiles =
                    listOf(
                        tile,
                        wide,
                        tile.copy(id = "c", grid = null, bounds = TileRect(1500f, 0f, 480f, 300f)),
                        tile.copy(id = "far", bounds = TileRect(2000f, 0f, 480f, 300f)),
                    ),
                focusedTileId = "b",
                fullscreenTileId = "b",
            )
        assertEquals(
            mapOf(
                "a" to fullscreenGrid(20f, 960, 600, measure),
                "b" to fullscreenGrid(40f * 2, 960, 600, measure),
            ),
            saved.fullscreenFits(mapOf("b" to 2f), 960, 600, 2f, measure),
        )
        assertEquals(
            mapOf(
                "a" to fullscreenGrid(20f * 1.5f, 960, 600, measure),
                "b" to fullscreenGrid(40f, 960, 600, measure),
            ),
            saved.fullscreenFits(mapOf("a" to 1.5f, "far" to 3f), 960, 600, 2f, measure),
        )
        assertEquals(30f, tile.fullscreenFontPixels(1.5f, 2f, measure)!!, .01f)
        val snap: (Float) -> Float = { it * .9f }
        assertEquals(
            mapOf(
                "a" to fullscreenGrid(18f, 960, 600, measure),
                "b" to fullscreenGrid(72f, 960, 600, measure),
            ),
            saved.fullscreenFits(mapOf("b" to 2f), 960, 600, 2f, measure, snap),
        )
        assertTrue(
            saved
                .copy(fullscreenTileId = null)
                .fullscreenFits(mapOf("a" to 2f), 960, 600, 2f, measure)
                .isEmpty(),
        )
    }
}
