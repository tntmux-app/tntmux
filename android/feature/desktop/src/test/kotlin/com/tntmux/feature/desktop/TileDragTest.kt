package com.tntmux.feature.desktop

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.host
import com.tntmux.core.workspace.TileGridResize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** How a tile's drag by its title or its grip moves or resizes it. */
class TileDragTest {
    private val start = TileRect(20f, 40f, 480f, 272f)
    private val metrics = WindowRenderMetrics(TerminalGrid(80, 24), 24f, 12f, 20f, 960, 480)
    private val tile =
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

    private fun drag(
        resize: Boolean,
        zoom: Float = 1f,
        scale: Boolean = false,
        snap: DesktopMoveSnap? = null,
    ) = TileDrag(tile, resize, 1L, zoom, metrics, scale, snap)

    @Test
    fun aTitlesDragMovesTheTileByTheFingersDpAtTheZoomItStartedAtAndSnapsIt() {
        val viewport = DesktopViewport()
        // At density 2 and zoom 0.5, a finger's pixel is a dp of the desktop. A move fits no cells.
        val move = drag(resize = false, zoom = 0.5f)
        assertEquals(
            TileDragPreview(start.moved(30f, -10f), null),
            move.move(30f, -10f, 2f, viewport, snapX = true, snapY = true),
        )
        // Each move adds to the drag so far.
        assertEquals(
            TileDragPreview(start.moved(40f, 0f), null),
            move.move(10f, 10f, 2f, viewport, snapX = true, snapY = true),
        )
        assertNull(move.result)
        // Near the desktop's left edge, the tile snaps to it.
        val snapped = drag(resize = false, snap = DesktopMoveSnap(1000f, 800f, listOf()))
        assertEquals(
            TileDragPreview(start.copy(x = 0f), null),
            snapped.move(-30f, 0f, 2f, viewport, snapX = true, snapY = true),
        )
    }

    @Test
    fun aGripsDragFitsWholeCellsOrElseScalesTheTextAndPreviewsTheTile() {
        val viewport = DesktopViewport()
        // At density 4 and zoom 0.5, as at density 2 and zoom 1, 120 pixels are 60 dp and 10
        // columns.
        val cells = drag(resize = true, zoom = 0.5f)
        val fitted = TileGridResize(start.resized(60f, 0f), TerminalGrid(90, 24), 12f)
        assertEquals(
            TileDragPreview(
                fitted.bounds,
                tile.copy(
                    bounds = fitted.bounds,
                    grid = fitted.grid,
                    textSize = TileTextSize(12f, fitted.grid),
                ),
            ),
            cells.move(120f, 0f, 4f, viewport, snapX = true, snapY = true),
        )
        assertEquals(fitted, cells.result)
        // A tile that scales its text keeps its grid, drops its text size, and fits nothing.
        val scaled = drag(resize = true, scale = true)
        val bounds = start.resized(60f, 10f)
        assertEquals(
            TileDragPreview(bounds, tile.copy(bounds = bounds, textSize = null)),
            scaled.move(120f, 20f, 2f, viewport, snapX = true, snapY = true),
        )
        assertNull(scaled.result)
    }

    @Test
    fun autoPanAdvancesTileAndCameraInLockstepAndClampsAtCoordinateLimits() {
        val other = TileRect(200f, 44f, 300f, 200f)
        val move = drag(resize = false, snap = DesktopMoveSnap(1000f, 800f, listOf(other)))
        val camera = DesktopViewport(0f, 0f, 1f)
        // Panning horizontally suppresses X snap while Y still snaps to the adjacent tile's top.
        val step = move.autoPan(190f, 0f, camera, snapX = false, snapY = true)!!
        assertEquals(DesktopViewport(190f, 0f, 1f), step.camera)
        assertEquals(start.copy(x = 210f, y = 44f), step.bounds)
        // Zero delta and resize drags return null.
        assertNull(move.autoPan(0f, 0f, step.camera, snapX = true, snapY = true))
        assertNull(drag(resize = true).autoPan(20f, 0f, camera, snapX = false, snapY = true))

        // Near TileRect's +1,000,000 limit, camera and tile advance by the exact same clamped
        // delta.
        val nearLimit =
            TileDrag(
                tile.copy(bounds = start.copy(x = 999_950f, y = -999_960f)),
                resize = false,
                edit = 2L,
                zoom = 1f,
                metrics = null,
                scale = false,
                snap = null,
            )
        val edgeCamera = DesktopViewport(999_800f, -999_800f, 1f)
        val clamped = nearLimit.autoPan(120f, -100f, edgeCamera, snapX = false, snapY = false)!!
        assertEquals(DesktopViewport(999_850f, -999_840f, 1f), clamped.camera)
        assertEquals(start.copy(x = 1_000_000f, y = -1_000_000f), clamped.bounds)
        // Pushing further against the limit moves neither camera nor tile and reports pinned.
        assertNull(nearLimit.autoPan(50f, -50f, clamped.camera, snapX = false, snapY = false))
        assertTrue(nearLimit.autoPanPinned(50f, -50f))
        assertTrue(nearLimit.autoPanPinned(0f, -50f))
        assertTrue(nearLimit.autoPanPinned(50f, 0f))
        assertFalse(nearLimit.autoPanPinned(0f, 0f))
        assertFalse(nearLimit.autoPanPinned(-50f, -50f))
        assertFalse(nearLimit.autoPanPinned(50f, 50f))
        assertTrue(drag(resize = true).autoPanPinned(10f, 0f))

        // Direct move() clamps at +/-1,000,000 without winding up overflow, so reverse auto-pan
        // immediately moves tile and camera in lockstep.
        val movedToWall =
            TileDrag(
                tile.copy(bounds = start.copy(x = 999_990f, y = -999_990f)),
                resize = false,
                edit = 3L,
                zoom = 1f,
                metrics = null,
                scale = false,
                snap = null,
            )
        val wallPreview =
            movedToWall.move(200f, -200f, density = 1f, edgeCamera, snapX = false, snapY = false)
        assertEquals(start.copy(x = 1_000_000f, y = -1_000_000f), wallPreview.bounds)
        val reversed = movedToWall.autoPan(-40f, 30f, edgeCamera, snapX = false, snapY = false)!!
        assertEquals(DesktopViewport(999_760f, -999_770f, 1f), reversed.camera)
        assertEquals(start.copy(x = 999_960f, y = -999_970f), reversed.bounds)

        // A sub-ULP step on a large non-pinned coordinate returns null without reporting pinned.
        val largeCoord =
            TileDrag(
                tile.copy(bounds = start.copy(x = 600_000f, y = -600_000f)),
                resize = false,
                edit = 4L,
                zoom = 8f,
                metrics = null,
                scale = false,
                snap = null,
            )
        assertNull(
            largeCoord.autoPan(0.01f, 0f, DesktopViewport(600_000f, -600_000f, 8f), false, true),
        )
        assertFalse(largeCoord.autoPanPinned(0.01f, 0f))
    }
}
