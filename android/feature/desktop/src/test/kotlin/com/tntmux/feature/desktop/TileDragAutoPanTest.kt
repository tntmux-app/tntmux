package com.tntmux.feature.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM rules for edge-band auto-panning during a tile-move drag. */
class TileDragAutoPanTest {
    @Test
    fun edgeBandsRampQuadraticallyOnAllFourEdgesAndStayIdleInCenter() {
        val pan =
            TileDragAutoPan(startX = 200f, startY = 200f, width = 400f, height = 300f, density = 1f)
        // Interior dead zone stays inactive.
        assertFalse(pan.updatePointer(200f, 150f, 400f, 300f))
        assertEquals(0f, pan.vx, 0f)
        assertEquals(0f, pan.vy, 0f)
        // Exact band boundary is still outside.
        assertFalse(pan.updatePointer(48f, 48f, 400f, 300f))
        assertFalse(pan.updatePointer(352f, 252f, 400f, 300f))

        // Midpoint of left band (x = 24 -> t = 0.5): 60 + 420 * 0.25 = 165 dp/s left.
        assertTrue(pan.updatePointer(24f, 150f, 400f, 300f))
        assertEquals(-165f, pan.vx, 1e-4f)
        assertEquals(0f, pan.vy, 0f)

        // At and beyond right bezel (x = 400, x = 420 -> t = 1): capped at 480 dp/s right.
        assertTrue(pan.updatePointer(400f, 150f, 400f, 300f))
        assertEquals(480f, pan.vx, 1e-4f)
        assertTrue(pan.updatePointer(420f, 150f, 400f, 300f))
        assertEquals(480f, pan.vx, 1e-4f)

        // Top and bottom bands, plus diagonal corner (both axes active simultaneously).
        assertTrue(pan.updatePointer(0f, 0f, 400f, 300f))
        assertEquals(-480f, pan.vx, 1e-4f)
        assertEquals(-480f, pan.vy, 1e-4f)
        assertTrue(pan.updatePointer(376f, 276f, 400f, 300f))
        assertEquals(165f, pan.vx, 1e-4f)
        assertEquals(165f, pan.vy, 1e-4f)
    }

    @Test
    fun bandWidthClampsToOneThirdOfNarrowViewportsAndRespectsDensity() {
        // At density 2, 48 dp = 96 px; on a 180 px wide viewport, band clamps to 180 / 3 = 60 px.
        val pan =
            TileDragAutoPan(startX = 90f, startY = 150f, width = 180f, height = 300f, density = 2f)
        // Middle third (60..120) stays idle; bands never overlap.
        assertFalse(pan.updatePointer(60f, 150f, 180f, 300f))
        assertFalse(pan.updatePointer(120f, 150f, 180f, 300f))
        // Halfway into the clamped 60 px left band (x = 30 -> t = 0.5): -165 dp/s.
        assertTrue(pan.updatePointer(30f, 150f, 180f, 300f))
        assertEquals(-165f, pan.vx, 1e-4f)
        // Halfway into the unclamped 96 px top band (y = 48 -> t = 0.5): -165 dp/s.
        assertTrue(pan.updatePointer(90f, 48f, 180f, 300f))
        assertEquals(0f, pan.vx, 0f)
        assertEquals(-165f, pan.vy, 1e-4f)
    }

    @Test
    fun worldDeltaIsZoomInvariantAndClampsFrameDuration() {
        val pan =
            TileDragAutoPan(startX = 200f, startY = 200f, width = 400f, height = 300f, density = 1f)
        assertTrue(pan.updatePointer(400f, 0f, 400f, 300f))
        // 480 dp/s * 0.02 s = 9.6 screen dp -> 19.2 world dp at zoom 0.5, 4.8 world dp at zoom 2.
        assertEquals(19.2f, pan.worldDx(0.02f, zoom = 0.5f), 1e-4f)
        assertEquals(-4.8f, pan.worldDy(0.02f, zoom = 2f), 1e-4f)
        // dt > 50 ms clamps to 0.05 s so a frame stall never teleports the tile.
        assertEquals(24f, pan.worldDx(0.5f, zoom = 1f), 1e-4f)
        assertEquals(-24f, pan.worldDy(10f, zoom = 1f), 1e-4f)
        // Zero, negative, and non-finite dt or zoom move nothing.
        for (badDt in listOf(0f, -0.01f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertEquals(0f, pan.worldDx(badDt, zoom = 1f), 0f)
            assertEquals(0f, pan.worldDy(badDt, zoom = 1f), 0f)
        }
        for (badZoom in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertEquals(0f, pan.worldDx(0.02f, zoom = badZoom), 0f)
            assertEquals(0f, pan.worldDy(0.02f, zoom = badZoom), 0f)
        }
        // Idle axis yields 0f even for positive dt.
        assertTrue(pan.updatePointer(400f, 150f, 400f, 300f))
        assertEquals(0f, pan.worldDy(0.02f, zoom = 1f), 0f)
    }

    @Test
    fun initialInBandEdgesStartDisarmedUntilLeavingOrPushing4DpCloser() {
        // Top-left corner start: both left and top start disarmed; right and bottom start armed.
        val corner =
            TileDragAutoPan(startX = 20f, startY = 16f, width = 400f, height = 300f, density = 2f)
        // At density 2, band = 96 px and re-arm push = 8 px.
        assertFalse(corner.updatePointer(20f, 16f, 400f, 300f))
        // Nudging < 4 dp closer stays disarmed.
        assertFalse(corner.updatePointer(13f, 9f, 400f, 300f))
        // Exiting the left band arms left while top remains disarmed.
        assertFalse(corner.updatePointer(120f, 16f, 400f, 300f))
        assertTrue(corner.updatePointer(48f, 16f, 400f, 300f))
        assertTrue(corner.vx < 0f)
        assertEquals(0f, corner.vy, 0f)
        // Pushing >= 4 dp (8 px) closer to top (16 -> 8) arms top immediately.
        assertTrue(corner.updatePointer(200f, 8f, 400f, 300f))
        assertEquals(0f, corner.vx, 0f)
        assertTrue(corner.vy < 0f)

        // Bottom-right corner start: both right and bottom start disarmed.
        val bottomRight =
            TileDragAutoPan(startX = 380f, startY = 280f, width = 400f, height = 300f, density = 1f)
        assertFalse(bottomRight.updatePointer(383f, 283f, 400f, 300f))
        // Pushing >= 4 dp closer to right (380 -> 384) arms right; bottom stays disarmed.
        assertTrue(bottomRight.updatePointer(384f, 280f, 400f, 300f))
        assertTrue(bottomRight.vx > 0f)
        assertEquals(0f, bottomRight.vy, 0f)
        // Exiting bottom band (y <= 252) arms bottom for later re-entry.
        assertFalse(bottomRight.updatePointer(200f, 252f, 400f, 300f))
        assertTrue(bottomRight.updatePointer(200f, 280f, 400f, 300f))
        assertTrue(bottomRight.vy > 0f)
        // Pushing >= 4 dp closer to bottom directly from a disarmed start also arms bottom.
        val bottomPush =
            TileDragAutoPan(startX = 200f, startY = 280f, width = 400f, height = 300f, density = 1f)
        assertFalse(bottomPush.updatePointer(200f, 283f, 400f, 300f))
        assertTrue(bottomPush.updatePointer(200f, 284f, 400f, 300f))
        assertTrue(bottomPush.vy > 0f)
        // Pushing >= 4 dp closer to left directly from a disarmed start arms left.
        val leftPush =
            TileDragAutoPan(startX = 20f, startY = 150f, width = 400f, height = 300f, density = 1f)
        assertFalse(leftPush.updatePointer(17f, 150f, 400f, 300f))
        assertTrue(leftPush.updatePointer(16f, 150f, 400f, 300f))
        assertTrue(leftPush.vx < 0f)
        // Exiting top band arms top for later re-entry.
        val topExit =
            TileDragAutoPan(startX = 200f, startY = 10f, width = 400f, height = 300f, density = 1f)
        assertFalse(topExit.updatePointer(200f, 48f, 400f, 300f))
        assertTrue(topExit.updatePointer(200f, 20f, 400f, 300f))
        assertTrue(topExit.vy < 0f)
        // Exiting right band arms right for later re-entry.
        val rightExit =
            TileDragAutoPan(startX = 390f, startY = 150f, width = 400f, height = 300f, density = 1f)
        assertFalse(rightExit.updatePointer(352f, 150f, 400f, 300f))
        assertTrue(rightExit.updatePointer(380f, 150f, 400f, 300f))
        assertTrue(rightExit.vx > 0f)
    }

    @Test
    fun refreshHandlesViewportResizesAndDegenerateDimensionsSafely() {
        val pan =
            TileDragAutoPan(startX = 200f, startY = 150f, width = 400f, height = 300f, density = 1f)
        assertTrue(pan.updatePointer(380f, 150f, 400f, 300f))
        // Viewport grows wider so x = 380 is no longer in the right edge band.
        assertFalse(pan.refresh(width = 600f, height = 300f))
        assertEquals(0f, pan.vx, 0f)
        // Degenerate or non-finite sizes never divide by zero or produce NaN.
        assertFalse(pan.refresh(width = 0f, height = 300f))
        assertFalse(pan.refresh(width = 400f, height = 0f))
        assertFalse(pan.refresh(width = Float.NaN, height = 300f))
        assertFalse(pan.refresh(width = 400f, height = Float.NaN))
        assertFalse(TileDragAutoPan(10f, 10f, 0f, 300f, density = 1f).refresh(0f, 300f))
        assertFalse(TileDragAutoPan(10f, 10f, 400f, 0f, density = 1f).refresh(400f, 0f))
        assertFalse(
            TileDragAutoPan(10f, 10f, Float.NaN, 300f, density = 1f).refresh(Float.NaN, 300f),
        )
        val badDensity = TileDragAutoPan(0f, 0f, 400f, 300f, density = 0f)
        assertFalse(badDensity.updatePointer(10f, 10f, 400f, 300f))
    }
}
