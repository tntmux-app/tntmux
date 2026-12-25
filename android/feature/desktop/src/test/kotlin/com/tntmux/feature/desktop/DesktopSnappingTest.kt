package com.tntmux.feature.desktop

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.TileRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DesktopSnappingTest {
    private val viewport = DesktopViewport()

    private fun model(others: List<TileRect> = emptyList()) = DesktopMoveSnap(1000f, 800f, others)

    private fun DesktopMoveSnap.snap(requested: TileRect, viewport: DesktopViewport): TileRect =
        snap(requested, viewport, snapX = true, snapY = true)

    private fun tile(x: Float, y: Float) = TileRect(x, y, 200f, 160f)

    @Test
    fun viewportCornersSnapInsideWithoutResizingAndInteriorRemainsFree() {
        assertEquals(tile(0f, 0f), model().snap(tile(11f, -12f), viewport))
        assertEquals(tile(800f, 640f), model().snap(tile(788f, 651f), viewport))
        assertEquals(tile(-13f, -13f), model().snap(tile(-13f, -13f), viewport))
        assertEquals(tile(450f, 300f), model().snap(tile(450f, 300f), viewport))
        // Even an oversized tile can align one edge without changing its dimensions.
        val oversized = TileRect(-2f, 4f, 2000f, 1800f)
        assertEquals(oversized.copy(x = 0f, y = 0f), model().snap(oversized, viewport))
    }

    @Test
    fun allOtherTileEdgesSupportAdjacencyAndMatchingAlignment() {
        val other = TileRect(300f, 250f, 260f, 220f)
        for (x in listOf(300f, 560f, 100f, 360f)) {
            assertEquals(tile(x, 280f), model(listOf(other)).snap(tile(x + 9f, 280f), viewport))
        }
        for (y in listOf(250f, 470f, 90f, 310f)) {
            assertEquals(tile(400f, y), model(listOf(other)).snap(tile(400f, y - 9f), viewport))
        }
        assertEquals(tile(100f, 90f), model(listOf(other)).snap(tile(108f, 98f), viewport))
    }

    @Test
    fun distantOrthogonalTilesDoNotCreateInvisibleAlignmentLines() {
        val other = tile(300f, 300f)
        assertEquals(tile(305f, 700f), model(listOf(other)).snap(tile(305f, 700f), viewport))
        assertEquals(tile(305f, 20f), model(listOf(other)).snap(tile(305f, 20f), viewport))
        assertEquals(tile(700f, 305f), model(listOf(other)).snap(tile(700f, 305f), viewport))
        assertEquals(tile(20f, 305f), model(listOf(other)).snap(tile(20f, 305f), viewport))
        // The 12-screen-dp orthogonal allowance joins near corners, but no farther.
        assertEquals(300f, model(listOf(other)).snap(tile(305f, 472f), viewport).x, 0f)
        assertEquals(305f, model(listOf(other)).snap(tile(305f, 473f), viewport).x, 0f)
        assertEquals(300f, model(listOf(other)).snap(tile(305f, 128f), viewport).x, 0f)
        assertEquals(305f, model(listOf(other)).snap(tile(305f, 127f), viewport).x, 0f)
        assertEquals(300f, model(listOf(other)).snap(tile(512f, 305f), viewport).y, 0f)
        assertEquals(305f, model(listOf(other)).snap(tile(513f, 305f), viewport).y, 0f)
        assertEquals(300f, model(listOf(other)).snap(tile(88f, 305f), viewport).y, 0f)
        assertEquals(305f, model(listOf(other)).snap(tile(87f, 305f), viewport).y, 0f)
    }

    @Test
    fun nearestAlignmentWinsAndTiesDoNotDependOnTileStackingOrder() {
        val left = tile(300f, 200f)
        val right = tile(310f, 200f)
        for (others in listOf(listOf(left, right), listOf(right, left))) {
            assertEquals(300f, model(others).snap(tile(305f, 270f), viewport).x, 0f)
            assertEquals(310f, model(others).snap(tile(307f, 270f), viewport).x, 0f)
        }
    }

    @Test
    fun stickyHysteresisHoldsTo28DpStaysFreeOnSmallNudgeAndRearmsPast44Dp() {
        val snap = model()
        assertEquals(tile(0f, 200f), snap.snap(tile(12f, 200f), viewport))
        assertEquals(tile(0f, 200f), snap.snap(tile(20f, 200f), viewport))
        assertEquals(tile(0f, 200f), snap.snap(tile(28f, 200f), viewport))
        assertEquals(tile(29f, 200f), snap.snap(tile(29f, 200f), viewport))
        // Nudging back near the escaped edge stays free up to and including 44 dp.
        assertEquals(tile(4f, 200f), snap.snap(tile(4f, 200f), viewport))
        assertEquals(tile(44f, 200f), snap.snap(tile(44f, 200f), viewport))
        assertEquals(tile(4f, 200f), snap.snap(tile(4f, 200f), viewport))
        assertEquals(tile(-4f, 200f), snap.snap(tile(-4f, 200f), viewport))
        // Dragging past 44 dp re-arms the edge so returning later in the same drag snaps again.
        assertEquals(tile(45f, 200f), snap.snap(tile(45f, 200f), viewport))
        assertEquals(tile(0f, 200f), snap.snap(tile(10f, 200f), viewport))
        // Negative-direction release (28/29 dp) and re-arm (44/45 dp) are symmetric.
        assertEquals(tile(0f, 200f), snap.snap(tile(-28f, 200f), viewport))
        assertEquals(tile(-29f, 200f), snap.snap(tile(-29f, 200f), viewport))
        assertEquals(tile(-44f, 200f), snap.snap(tile(-44f, 200f), viewport))
        assertEquals(tile(-4f, 200f), snap.snap(tile(-4f, 200f), viewport))
        assertEquals(tile(-45f, 200f), snap.snap(tile(-45f, 200f), viewport))
        assertEquals(tile(0f, 200f), snap.snap(tile(-10f, 200f), viewport))
        // A fast jump directly past rearm does not leave the old edge stuck in escaped.
        assertEquals(tile(60f, 200f), snap.snap(tile(60f, 200f), viewport))
        assertEquals(tile(0f, 200f), snap.snap(tile(10f, 200f), viewport))
        // A fresh drag always starts armed.
        assertEquals(tile(0f, 200f), model().snap(tile(2f, 200f), viewport))
        // Jumping directly from a latched left edge to the right edge snaps on that same call.
        assertEquals(tile(800f, 200f), snap.snap(tile(790f, 200f), viewport))
        assertEquals(tile(771f, 200f), snap.snap(tile(771f, 200f), viewport))
        assertEquals(tile(799f, 200f), snap.snap(tile(799f, 200f), viewport))
    }

    @Test
    fun xAndYSnapAndEscapeIndependentlyWithoutJitteringBetweenNearbyCandidates() {
        val snap = model(listOf(tile(10f, 300f)))
        assertEquals(tile(0f, 300f), snap.snap(tile(1f, 302f), viewport))
        // Closer x=10 must not steal latch while within 28 dp release.
        assertEquals(tile(0f, 300f), snap.snap(tile(18f, 304f), viewport))
        assertEquals(tile(29f, 300f), snap.snap(tile(29f, 306f), viewport))
        // A different x edge remains available after escaping x=0.
        assertEquals(tile(10f, 300f), snap.snap(tile(2f, 308f), viewport))
        assertEquals(tile(10f, 329f), snap.snap(tile(10f, 329f), viewport))
        assertEquals(tile(10f, 301f), snap.snap(tile(10f, 301f), viewport))
    }

    @Test
    fun leavingOrthogonalProximityReleasesTileAlignmentRatherThanDraggingItsGuideForever() {
        val snap = model(listOf(tile(300f, 300f)))
        assertEquals(tile(300f, 350f), snap.snap(tile(305f, 350f), viewport))
        assertEquals(tile(305f, 700f), snap.snap(tile(305f, 700f), viewport))
        assertEquals(tile(305f, 350f), snap.snap(tile(305f, 350f), viewport))
    }

    @Test
    fun driftingInsideStickyZoneKeepsFlushPerpendicularAlignmentUntilRelease() {
        val other = tile(100f, 300f)
        val snap = model(listOf(other))
        // Snap flush right of other (x=300) and top-aligned with other (y=300).
        assertEquals(tile(300f, 300f), snap.snap(tile(304f, 302f), viewport))
        // Drifting 20 dp right stays inside 28 dp release on X and keeps Y latched at 300.
        assertEquals(tile(300f, 300f), snap.snap(tile(320f, 300f), viewport))
        // Past 28 dp on X releases both X and the now-distant perpendicular Y alignment.
        assertEquals(tile(329f, 305f), snap.snap(tile(329f, 305f), viewport))
    }

    @Test
    fun captureReleaseAndRearmDistancesAreScreenDpAndTrackLiveViewport() {
        for (zoom in listOf(.05f, .5f, 1f, 2f, 8f)) {
            val camera = DesktopViewport(-100f, 200f, zoom)
            fun moved(screenDx: Float) = tile(camera.x + screenDx / zoom, camera.y + 300f / zoom)
            val snap = DesktopMoveSnap(1000f, 800f, emptyList())
            assertEquals(camera.x, snap.snap(moved(12f), camera).x, .0001f)
            assertEquals(camera.x, snap.snap(moved(28f), camera).x, .0001f)
            assertEquals(moved(29f), snap.snap(moved(29f), camera))
            assertEquals(moved(4f), snap.snap(moved(4f), camera))
            assertEquals(moved(45f), snap.snap(moved(45f), camera))
            assertEquals(camera.x, snap.snap(moved(11f), camera).x, .0001f)

            // Shifting the viewport while latched immediately tracks the new viewport edge, and
            // panning back re-arms the original edge cleanly.
            val shifted = camera.copy(x = camera.x + 250f / zoom)
            assertEquals(
                shifted.x,
                snap.snap(tile(shifted.x + 8f / zoom, camera.y + 300f / zoom), shifted).x,
                .001f,
            )
            assertEquals(camera.x, snap.snap(moved(8f), camera).x, .001f)

            val lowerRight =
                tile(
                    camera.x + 1000f / zoom - 200f - 8f / zoom,
                    camera.y + 800f / zoom - 160f + 10f / zoom,
                )
            assertEquals(
                lowerRight.copy(
                    x = camera.x + 1000f / zoom - 200f,
                    y = camera.y + 800f / zoom - 160f,
                ),
                DesktopMoveSnap(1000f, 800f, emptyList()).snap(lowerRight, camera),
            )
        }
    }

    @Test
    fun unsafeTargetsAreIgnoredButNegativeSpaceAndLegalExtremesRemainAvailable() {
        val beyond = DesktopMoveSnap(1000f, 800f, emptyList())
        val edge = tile(1_000_000f, -1_000_000f)
        assertEquals(edge, beyond.snap(edge, DesktopViewport(1_000_003f, -1_000_003f)))
        assertEquals(
            tile(-300f, -400f),
            DesktopMoveSnap(1000f, 800f, emptyList())
                .snap(tile(-295f, -403f), DesktopViewport(-300f, -400f)),
        )
        assertEquals(
            tile(1_000_000f, -1_000_000f),
            DesktopMoveSnap(1000f, 800f, emptyList())
                .snap(tile(999_995f, -999_995f), DesktopViewport(1_000_000f, -1_000_000f)),
        )
    }

    @Test
    fun invalidViewportSizesFailBeforeDragging() {
        for (bad in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) {
                DesktopMoveSnap(bad, 800f, emptyList())
            }
            assertThrows(IllegalArgumentException::class.java) {
                DesktopMoveSnap(1000f, bad, emptyList())
            }
        }
    }

    @Test
    fun disablingOneAxisReleasesItsLatchWhilePerpendicularAxisStillSnaps() {
        val other = tile(300f, 300f)
        val snap = model(listOf(other))
        // Latch on both axes, then release X past 28 dp (within 44 dp) so x = 300 enters escaped.
        assertEquals(
            tile(300f, 300f),
            snap.snap(tile(304f, 303f), viewport, snapX = true, snapY = true),
        )
        assertEquals(
            tile(329f, 300f),
            snap.snap(tile(329f, 303f), viewport, snapX = true, snapY = true),
        )
        // Confirm x = 300 is genuinely escaped before suppressing X.
        assertEquals(
            tile(304f, 300f),
            snap.snap(tile(304f, 303f), viewport, snapX = true, snapY = true),
        )
        // Suppress X (for example, horizontal auto-pan): X returns raw and clears escaped, Y stays
        // snapped.
        assertEquals(
            tile(304f, 300f),
            snap.snap(tile(304f, 303f), viewport, snapX = false, snapY = true),
        )
        // Re-enabling X snaps cleanly again because escaped was cleared while X snapping was off.
        assertEquals(
            tile(300f, 300f),
            snap.snap(tile(304f, 303f), viewport, snapX = true, snapY = true),
        )
        // Suppress Y (for example, vertical auto-pan): Y returns raw, X stays snapped.
        assertEquals(
            tile(300f, 303f),
            snap.snap(tile(304f, 303f), viewport, snapX = true, snapY = false),
        )
        // Suppressing both axes (corner auto-pan) short-circuits with raw bounds and clears state.
        assertEquals(
            tile(304f, 303f),
            snap.snap(tile(304f, 303f), viewport, snapX = false, snapY = false),
        )
    }
}
