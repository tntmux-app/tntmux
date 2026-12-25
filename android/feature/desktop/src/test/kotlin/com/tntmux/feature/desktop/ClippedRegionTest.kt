package com.tntmux.feature.desktop

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.TileRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ClippedRegionTest {
    private val strings by lazy { DesktopStrings(RuntimeEnvironment.getApplication().resources) }

    @Test
    fun exactEdgesAbsentFocusAndUnmeasuredViewportHaveNoFeedback() {
        assertNull(clippedRegion(null, 100, 100))
        val rect = PixelRect(-1, -1, 102, 102)
        assertNull(clippedRegion(rect, 0, 100))
        assertNull(clippedRegion(rect, 100, 0))
        assertNull(clippedRegion(PixelRect(0, 0, 100, 100), 100, 100))
        assertNull(clippedRegion(PixelRect(20, 20, 10, 10), 100, 100))
    }

    @Test
    fun everyEdgeAndCornerDescribesPartialAndEntirelyOutsideContent() {
        val cases =
            listOf(
                PixelRect(-1, 20, 20, 20) to listOf(ClipEdge.LEFT),
                PixelRect(20, -1, 20, 20) to listOf(ClipEdge.TOP),
                PixelRect(81, 20, 20, 20) to listOf(ClipEdge.RIGHT),
                PixelRect(20, 81, 20, 20) to listOf(ClipEdge.BOTTOM),
                PixelRect(-1, -1, 102, 102) to ClipEdge.entries.toList(),
                PixelRect(81, 81, 20, 20) to listOf(ClipEdge.RIGHT, ClipEdge.BOTTOM),
            )
        for ((rect, edges) in cases) {
            val region = clippedRegion(rect, 100, 100)!!
            assertEquals("$rect", edges, region.edges)
            assertFalse("$rect", region.offscreen)
        }
        for (rect in
            listOf(
                PixelRect(-20, 20, 20, 20),
                PixelRect(20, -20, 20, 20),
                PixelRect(100, 20, 20, 20),
                PixelRect(20, 100, 20, 20),
                PixelRect(100, 100, 20, 20),
            )) {
            assertTrue("$rect is off-screen", clippedRegion(rect, 100, 100)!!.offscreen)
        }
        assertEquals(
            "Partly clipped: left, above, right, below",
            strings.describe(clippedRegion(PixelRect(-1, -1, 102, 102), 100, 100)!!),
        )
        assertEquals(
            "Off-screen: right, below",
            strings.describe(clippedRegion(PixelRect(100, 100, 20, 20), 100, 100)!!),
        )
    }

    @Test
    fun desktopPlacementRoundsOnceAndClampsExactlyLikeMeasuredTiles() {
        val camera = DesktopViewport(20f, 30f, .5f)
        assertEquals(
            PixelRect(-5, 5, 240, 180),
            TileRect(16.5f, 33.5f, 160f, 120f).desktopPixels(camera, 3f),
        )
        assertEquals(
            PixelRect(0, 0, 1, 1),
            TileRect(width = 160f, height = 120f).desktopPixels(DesktopViewport(zoom = .05f), .01f),
        )
        assertEquals(
            PixelRect(0, 0, 32766, 32766),
            TileRect(width = 100000f, height = 100000f)
                .desktopPixels(DesktopViewport(zoom = 8f), 2f),
        )
        // Subpixel positions that round onto the edge do not cause flickering indicators.
        val rounded = TileRect(-.4f, -.4f, 160f, 120f).desktopPixels(DesktopViewport(), 1f)
        assertNull(clippedRegion(rounded, 160, 120))
        assertEquals(
            listOf(ClipEdge.LEFT, ClipEdge.TOP),
            clippedRegion(
                    TileRect(-.6f, -.6f, 160f, 120f).desktopPixels(DesktopViewport(), 1f),
                    160,
                    120,
                )!!
                .edges,
        )
    }

    @Test
    fun gridOverflowUsesViewportNotNeighbouringTileGeometry() {
        assertEquals(
            listOf(ClipEdge.RIGHT),
            clippedRegion(PixelRect(0, 0, 301, 24), 300, 100)!!.edges,
        )
        assertEquals(
            listOf(ClipEdge.BOTTOM),
            clippedRegion(PixelRect(0, 0, 300, 800), 300, 100)!!.edges,
        )
        assertEquals(
            listOf(ClipEdge.RIGHT, ClipEdge.BOTTOM),
            clippedRegion(PixelRect(0, 0, 301, 800), 300, 100)!!.edges,
        )
    }

    @Test
    fun marksPointOutwardsAtEveryEdge() {
        assertEquals(ClipMark(0f, .5f, 1f, 0f, 1f, 1f), ClipEdge.LEFT.mark())
        assertEquals(ClipMark(.5f, 0f, 0f, 1f, 1f, 1f), ClipEdge.TOP.mark())
        assertEquals(ClipMark(1f, .5f, 0f, 0f, 0f, 1f), ClipEdge.RIGHT.mark())
        assertEquals(ClipMark(.5f, 1f, 0f, 0f, 1f, 0f), ClipEdge.BOTTOM.mark())
    }
}
