package com.tntmux.feature.desktop

import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TileExposureTest {
    @Test
    fun unionOcclusionClippingAndOnePixelEdgesAreExact() {
        val full = PixelRect(0, 0, 100, 100)
        assertEquals(emptySet<Int>(), exposedTileIndices(emptyList(), 100, 100))
        assertEquals(emptySet<Int>(), exposedTileIndices(listOf(full), 0, 100))
        assertEquals(setOf(0), exposedTileIndices(listOf(full), 100, 100))
        assertEquals(setOf(1), exposedTileIndices(listOf(full, full), 100, 100))
        assertEquals(
            setOf(1, 2),
            exposedTileIndices(
                listOf(
                    full,
                    PixelRect(0, 0, 50, 100),
                    PixelRect(50, 0, 50, 100),
                ),
                100,
                100,
            ),
        )
        assertEquals(
            setOf(0, 1, 2),
            exposedTileIndices(
                listOf(
                    full,
                    PixelRect(0, 0, 49, 100),
                    PixelRect(50, 0, 50, 100),
                ),
                100,
                100,
            ),
        )
        assertEquals(
            setOf(0, 1),
            exposedTileIndices(listOf(full, PixelRect(25, 25, 50, 50)), 100, 100),
        )
        assertEquals(
            setOf(0, 1),
            exposedTileIndices(
                listOf(
                    PixelRect(-99, -99, 100, 100),
                    PixelRect(99, 99, 100, 100),
                    PixelRect(100, 0, 10, 10),
                    PixelRect(0, 100, 10, 10),
                ),
                100,
                100,
            ),
        )
        assertEquals(
            setOf(0, 1),
            exposedTileIndices(
                listOf(
                    PixelRect(0, 0, 30, 30),
                    PixelRect(70, 70, 30, 30),
                ),
                100,
                100,
            ),
        )
    }

    @Test
    fun partialExposureCountsCoveredAndOffScreenAreaOfExposedTilesOnly() {
        val tiles =
            listOf(
                PixelRect(0, 0, 100, 100), // under the next tile's corner
                PixelRect(50, 50, 100, 100), // fully inside, on top of the first
                PixelRect(-20, 0, 40, 40), // partly off-screen to the left
                PixelRect(500, 500, 10, 10), // entirely off-screen
                PixelRect(300, 300, 50, 50), // free-standing
                PixelRect(300, 300, 50, 50), // exactly covers the previous one
            )
        val exposed = exposedTileIndices(tiles, 400, 400)
        assertEquals(setOf(0, 1, 2, 5), exposed)
        assertEquals(
            setOf(0, 2),
            com.tntmux.feature.desktop.partiallyExposedTileIndices(tiles, 400, 400, exposed),
        )
    }
}
