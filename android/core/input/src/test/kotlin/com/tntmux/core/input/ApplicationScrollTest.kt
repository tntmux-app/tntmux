package com.tntmux.core.input

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ApplicationScrollTest {
    private val sgr = TerminalMouseMode(TerminalMouseTracking.DRAG, sgr = true)

    @Test
    fun fragmentedModesIgnoreControlStringsAndOnlyRealChangesAdvanceRevision() {
        val stream =
            "\u001b[?1002;1006h\u001b[?1006h\u001b]title\u001b[?1000l\u0007\u001bPqfake\u001b[?1003h\u001b\\"
        for (split in 0..stream.length) {
            val tracker = BracketedPasteModeTracker()
            tracker.accept(stream.take(split).encodeToByteArray())
            tracker.accept(stream.drop(split).encodeToByteArray())
            assertEquals(sgr, tracker.mouseMode)
            assertEquals(1L, tracker.mouseRevision)
            tracker.accept("\u001b[?1000l".encodeToByteArray())
            assertEquals(TerminalMouseTracking.OFF, tracker.mouseMode.tracking)
            assertEquals(2L, tracker.mouseRevision)
        }
    }

    @Test
    fun hardResetClearsMouseModesButTmuxIgnoredSoftResetRetainsThem() {
        for (reset in
            listOf("\u001bc", "\u001b]title\u001bc", "\u001bPqdata\u001bc", "\u001bP\u001bc")) {
            val tracker = BracketedPasteModeTracker(sgr)
            tracker.accept("\u001b[?2004h$reset".encodeToByteArray())
            assertEquals(TerminalMouseMode(), tracker.mouseMode)
            assertFalse(tracker.useBracketedPaste)
        }
        val tracker = BracketedPasteModeTracker(sgr)
        tracker.accept("\u001b[?2004h\u001b[!p".encodeToByteArray())
        assertEquals(sgr, tracker.mouseMode)
        assertFalse(tracker.useBracketedPaste)
    }

    @Test
    fun wheelDirectionsCoordinatesProtocolPrecedenceAndPressOnlyBatchesAreExact() {
        assertEquals(
            "\u001b[<64;501;2M\u001b[<64;501;2M",
            encodeMouseWheel(sgr.copy(utf8 = true), 500, 1, 2).decodeToString(),
        )
        assertEquals("\u001b[<65;1;1M", encodeMouseWheel(sgr, 0, 0, -1).decodeToString())
        assertArrayEquals(
            byteArrayOf(27, 91, 77, 96, 33, 33),
            encodeMouseWheel(sgr.copy(sgr = false), 0, 0, 1),
        )
        assertArrayEquals(
            byteArrayOf(27, 91, 77, 97, -1, -1),
            encodeMouseWheel(sgr.copy(sgr = false), 222, 222, -1),
        )
        assertEquals(
            "\u001b[M`" + 533.toChar() + 2033.toChar(),
            encodeMouseWheel(sgr.copy(sgr = false, utf8 = true), 500, 2000, 1).decodeToString(),
        )
        assertEquals(
            encodeMouseWheel(sgr, 0, 0, 32).size,
            encodeMouseWheel(sgr, 0, 0, Int.MAX_VALUE).size,
        )
        assertEquals(
            encodeMouseWheel(sgr, 0, 0, -32).size,
            encodeMouseWheel(sgr, 0, 0, Int.MIN_VALUE).size,
        )
    }

    @Test
    fun disabledZeroNegativeAndUnrepresentableCoordinatesNeverProduceBytes() {
        for ((mode, x, y, lines) in
            listOf(
                listOf(TerminalMouseMode(), 0, 0, 1),
                listOf(sgr, 0, 0, 0),
                listOf(sgr, -1, 0, 1),
                listOf(sgr, 0, -1, 1),
                listOf(sgr.copy(sgr = false), 223, 0, 1),
                listOf(sgr.copy(sgr = false), 0, 223, 1),
                listOf(sgr.copy(sgr = false, utf8 = true), 2015, 0, 1),
                listOf(sgr.copy(sgr = false, utf8 = true), 0, 2015, 1),
            )) {
            assertTrue(
                encodeMouseWheel(mode as TerminalMouseMode, x as Int, y as Int, lines as Int)
                    .isEmpty(),
            )
        }
    }

    @Test
    fun fractionalRowsReverseWithoutDriftAndExcessInputIsDroppedNotDeferred() {
        val sent = mutableListOf<Int>()
        val gesture =
            ApplicationScrollGesture(
                10.5f,
                { true },
                {
                    sent += it
                    true
                },
            )
        for (pixels in listOf(5f, 5f, .5f, 4f, -14.5f)) assertTrue(gesture.scroll(pixels))
        assertEquals(listOf(1, -1), sent)
        assertTrue(gesture.scroll(10_500f))
        assertTrue(gesture.scroll(0f))
        assertEquals(listOf(1, -1, 32), sent)
        assertTrue(gesture.scroll(-10_500f))
        assertEquals(-32, sent.last())
    }

    @Test
    fun invalidationAndSendFailureDrainPermanentlyWithoutLocalFallback() {
        var valid = true
        var calls = 0
        val gesture =
            ApplicationScrollGesture(
                10f,
                { valid },
                {
                    calls++
                    false
                },
            )
        assertFalse(gesture.scroll(10f))
        assertFalse(gesture.scroll(10f))
        assertEquals(1, calls)
        val sent = mutableListOf<Int>()
        val routed =
            ApplicationScrollGesture(
                10f,
                { valid },
                {
                    sent += it
                    true
                },
            )
        assertTrue(routed.scroll(50f))
        valid = false
        assertFalse(routed.scroll(50f))
        valid = true
        assertFalse(routed.scroll(50f))
        assertEquals("only the scroll before the invalidation", listOf(5), sent)
    }

    @Test
    fun routingRequiresFocusedLiveReporting() {
        // A scroll goes to the program only in a focused, live pane whose program tracks the mouse.
        // On the desktop, a routed gesture's mouse route (DesktopView's ApplicationPointer) holds
        // that pane's emulator, mouse mode, and focus.
        assertTrue(applicationScrollEnabled(true, true, sgr))
        assertFalse(applicationScrollEnabled(false, true, sgr))
        assertFalse(applicationScrollEnabled(true, false, sgr))
        assertFalse(applicationScrollEnabled(true, true, TerminalMouseMode()))
    }

    @Test
    fun scrollCannotDivideByInvalidOrUnmeasuredRowHeight() {
        for (height in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            try {
                ApplicationScrollGesture(height, { true }, { true })
                fail("Invalid row height must not create a scroll route")
            } catch (_: IllegalArgumentException) {}
        }
    }
}
