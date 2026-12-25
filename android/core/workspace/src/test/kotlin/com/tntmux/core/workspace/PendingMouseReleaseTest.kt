package com.tntmux.core.workspace

import com.tntmux.core.input.TerminalMouseMode
import com.tntmux.core.input.TerminalMouseTracking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingMouseReleaseTest {
    private val mode = TerminalMouseMode(TerminalMouseTracking.DRAG, sgr = true)

    @Test
    fun focusChangesRetainOnlyQueuedReleasesAndAccountForTheirBytes() {
        val buffer = BoundedInputBuffer()
        assertTrue(buffer.offer(4, 7u, byteArrayOf(1)))
        assertTrue(buffer.offerMouseRelease(4, 7u, byteArrayOf(2, 3)))
        assertTrue(buffer.offerPaste(4, 7u, byteArrayOf(4), false))
        buffer.clearForFocus()
        assertEquals(2, buffer.retainedBytes)
        val release = buffer.poll() as PendingMouseRelease
        assertArrayEquals(byteArrayOf(2, 3), release.payload)
        assertEquals(4L, release.generation)
        assertEquals(7uL, release.paneId)
        buffer.release(release)
        assertNull(buffer.poll())
        assertEquals(0, buffer.retainedBytes)
        assertFalse(buffer.offerMouseRelease(4, 7u, byteArrayOf()))
        assertFalse(buffer.offerMouseRelease(4, 7u, ByteArray(65_537)))
        assertTrue(buffer.offerMouseRelease(4, 7u, byteArrayOf(5)))
        buffer.clear()
        assertEquals(0, buffer.retainedBytes)
        repeat(16) {
            assertTrue(buffer.offerMouseRelease(4, 7u, ByteArray(INPUT_ITEM_BYTE_CAPACITY)))
        }
        assertFalse(buffer.offerMouseRelease(4, 7u, byteArrayOf(1)))
        buffer.clear()
        repeat(256) { assertTrue(buffer.offerMouseRelease(4, 7u, byteArrayOf(1))) }
        assertFalse(buffer.offerMouseRelease(4, 7u, byteArrayOf(1)))
        buffer.clear()
    }
}
