package com.tntmux.feature.desktop

import com.tntmux.ffi.PaneDivider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PaneDividerTest {
    @Test
    fun displacementUsesAxisCellSizeRoundsAndRejectsDegenerateMetrics() {
        assertEquals(3, dividerCells(25f, 10f))
        assertEquals(-3, dividerCells(-26f, 10f))
        assertEquals(0, dividerCells(4f, 10f))
        assertEquals(65535, dividerCells(Float.MAX_VALUE, .01f))
        assertEquals(-65535, dividerCells(-Float.MAX_VALUE, .01f))
        for ((delta, size) in
            listOf(
                Float.NaN to 1f,
                1f to Float.NaN,
                Float.POSITIVE_INFINITY to 1f,
                1f to Float.POSITIVE_INFINITY,
                1f to 0f,
                1f to -1f,
            )) assertEquals(0, dividerCells(delta, size))
    }

    @Test
    fun hitTestingUsesExtentAvailabilityNearestBoundaryAndStableTieOrder() {
        val vertical = PaneDivider(0u, true, 4u, 1u, 5u, true)
        val horizontal = PaneDivider(1u, false, 2u, 3u, 4u, true)
        val hidden = vertical.copy(id = 2u, available = false)
        val dividers = listOf(hidden, vertical, horizontal)
        fun pick(x: Float, y: Float) = pickDivider(dividers, x, y, 10f, 20f, 5f)
        assertEquals(vertical, pick(45f, 30f))
        assertEquals(horizontal, pick(30f, 70f))
        assertEquals(vertical, pick(45f, 70f))
        assertNull(pick(0f, 0f))
        assertNull(pick(45f, 0f))
        assertNull(pick(45f, 121f))
        assertNull(pick(19f, 70f))
        assertNull(pick(61f, 70f))
        assertEquals(vertical, pick(50f, 120f))
        assertNull(pickDivider(emptyList(), 0f, 0f, 1f, 1f, 24f))
    }
}
