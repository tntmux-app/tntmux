package com.tntmux.core.input

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApplicationPointerTest {
    private val mode = TerminalMouseMode(TerminalMouseTracking.DRAG, sgr = true)

    @Test
    fun cleanupUsesCurrentEncodingAndClampsOnlyWhenTheProtocolCannotRepresentTheLastCell() {
        val legacy = mode.copy(sgr = false)
        val utf8 = legacy.copy(utf8 = true)
        assertArrayEquals(
            byteArrayOf(27, 91, 77, 35, 43, 37),
            encodeMouseRelease(mode, legacy, 10, 4),
        )
        assertEquals(
            "\u001b[M#${283.toChar()}%",
            encodeMouseRelease(mode, utf8, 250, 4).decodeToString(),
        )
        assertArrayEquals(
            byteArrayOf(27, 91, 77, 35, -1, -1),
            encodeMouseRelease(mode, legacy, 250, 500),
        )
        assertArrayEquals(
            byteArrayOf(27, 91, 77, 35, 33, 33),
            encodeMouseRelease(mode, legacy, -1, -1),
        )
        assertEquals(
            "\u001b[M#${2047.toChar()}${2047.toChar()}",
            encodeMouseRelease(mode, utf8, 3000, 4000).decodeToString(),
        )
        assertEquals(
            "\u001b[<0;2147483648;2147483648m",
            encodeMouseRelease(legacy, mode.copy(utf8 = true), Int.MAX_VALUE, Int.MAX_VALUE)
                .decodeToString(),
        )
        assertEquals(
            "\u001b[<0;11;5m",
            encodeMouseRelease(mode, TerminalMouseMode(), 10, 4).decodeToString(),
        )
        assertArrayEquals(
            byteArrayOf(27, 91, 77, 35, 43, 37),
            encodeMouseRelease(legacy, TerminalMouseMode(), 10, 4),
        )
    }

    @Test
    fun buttonCoordinatesActionsTrackingAndEncodingsAreExact() {
        for (tracking in
            listOf(
                TerminalMouseTracking.PRESS,
                TerminalMouseTracking.DRAG,
                TerminalMouseTracking.MOTION,
            )) {
            val m = mode.copy(tracking = tracking)
            assertEquals(
                "\u001b[<0;3;4M",
                encodeMouseButton(m, 2, 3, MouseButtonAction.PRESS).decodeToString(),
            )
            assertEquals(
                "\u001b[<0;3;4m",
                encodeMouseButton(m, 2, 3, MouseButtonAction.RELEASE).decodeToString(),
            )
            if (tracking == TerminalMouseTracking.PRESS)
                assertTrue(encodeMouseButton(m, 2, 3, MouseButtonAction.MOVE).isEmpty())
            else
                assertEquals(
                    "\u001b[<32;3;4M",
                    encodeMouseButton(m, 2, 3, MouseButtonAction.MOVE).decodeToString(),
                )
        }
        for (action in MouseButtonAction.entries) {
            val button =
                when (action) {
                    MouseButtonAction.PRESS -> 32
                    MouseButtonAction.MOVE -> 64
                    MouseButtonAction.RELEASE -> 35
                }
            assertArrayEquals(
                byteArrayOf(27, 91, 77, button.toByte(), -1, -1),
                encodeMouseButton(mode.copy(sgr = false), 222, 222, action),
            )
            assertEquals(
                "\u001b[M${button.toChar()}${2033.toChar()}${533.toChar()}",
                encodeMouseButton(mode.copy(sgr = false, utf8 = true), 2000, 500, action)
                    .decodeToString(),
            )
            assertTrue(
                encodeMouseButton(mode.copy(tracking = TerminalMouseTracking.OFF), 0, 0, action)
                    .isEmpty(),
            )
            for ((x, y) in listOf(-1 to 0, 0 to -1)) assertTrue(
                encodeMouseButton(mode, x, y, action).isEmpty(),
            )
            for ((x, y) in listOf(223 to 0, 0 to 223)) assertTrue(
                encodeMouseButton(mode.copy(sgr = false), x, y, action).isEmpty(),
            )
            for ((x, y) in listOf(2015 to 0, 0 to 2015)) assertTrue(
                encodeMouseButton(mode.copy(sgr = false, utf8 = true), x, y, action).isEmpty(),
            )
        }
        assertEquals(
            "\u001b[<0;2147483648;2147483648m",
            encodeMouseButton(
                    mode.copy(utf8 = true),
                    Int.MAX_VALUE,
                    Int.MAX_VALUE,
                    MouseButtonAction.RELEASE,
                )
                .decodeToString(),
        )
    }

    @Test
    fun clicksAndDragsBalancePressesAndDeduplicateSameCellMotion() {
        val bytes = mutableListOf<String>()
        val pointer =
            ApplicationPointer(
                mode,
                0,
                1,
                10f,
                { true },
                { b, release ->
                    assertFalse(release)
                    bytes += b.decodeToString()
                    true
                },
                { x, y -> bytes += encodeMouseRelease(mode, mode, x, y).decodeToString() },
            )
        assertTrue(pointer.drag(0, 1))
        assertTrue(pointer.drag(0, 1))
        assertTrue(pointer.drag(4, 5))
        assertTrue(pointer.drag(4, 6))
        pointer.cancel()
        pointer.cancel()
        assertEquals(
            listOf("\u001b[<0;1;2M", "\u001b[<32;5;6M", "\u001b[<32;5;7M", "\u001b[<0;5;7m"),
            bytes,
        )
        assertFalse(pointer.drag(7, 8))
        assertFalse(pointer.click())
        assertFalse(pointer.scroll(10f))
        val click =
            ApplicationPointer(
                mode,
                2,
                3,
                10f,
                { true },
                { b, _ ->
                    bytes += b.decodeToString()
                    true
                },
                { x, y -> bytes += encodeMouseRelease(mode, mode, x, y).decodeToString() },
            )
        assertTrue(click.click())
        assertFalse(click.click())
        assertEquals(listOf("\u001b[<0;3;4M", "\u001b[<0;3;4m"), bytes.takeLast(2))
    }

    @Test
    fun invalidationAndFailedWritesDrainWithoutReplayAndReleaseOnlyAnActualPress() {
        for (failureAt in 0..2) {
            var valid = true
            var writes = 0
            var releases = 0
            val pointer =
                ApplicationPointer(
                    mode,
                    0,
                    0,
                    10f,
                    { valid },
                    { _, _ -> ++writes != failureAt },
                    { _, _ -> releases++ },
                )
            val result = pointer.drag(2, 3)
            assertEquals(failureAt == 0, result)
            valid = false
            assertFalse(pointer.drag(3, 4))
            valid = true
            assertFalse(pointer.click())
            pointer.cancel()
            assertEquals(if (failureAt == 1) 0 else 1, releases)
        }
        var writes = 0
        val absent =
            ApplicationPointer(
                mode,
                0,
                0,
                10f,
                { false },
                { _, _ ->
                    writes++
                    true
                },
                { _, _ -> error("no press") },
            )
        assertFalse(absent.click())
        assertEquals(0, writes)
        val failed =
            ApplicationPointer(
                mode,
                0,
                0,
                10f,
                { true },
                { _, _ -> false },
                { _, _ -> error("no press") },
            )
        assertFalse(failed.click())
        val wheel =
            ApplicationPointer(
                mode,
                0,
                0,
                10f,
                { true },
                { _, _ -> false },
                { _, _ -> error("no press") },
            )
        assertFalse(wheel.scroll(10f))
        assertFalse(wheel.scroll(10f))
    }

    @Test
    fun pressOnlyAndOutOfRangeMotionStillReleaseAtAnEncodableCell() {
        val reports = mutableListOf<String>()
        val pointer =
            ApplicationPointer(
                mode.copy(tracking = TerminalMouseTracking.PRESS),
                0,
                0,
                10f,
                { true },
                { b, _ ->
                    reports += b.decodeToString()
                    true
                },
                { x, y -> reports += encodeMouseRelease(mode, mode, x, y).decodeToString() },
            )
        assertTrue(pointer.drag(3, 4))
        pointer.cancel()
        assertEquals(listOf("\u001b[<0;1;1M", "\u001b[<0;4;5m"), reports)
        val legacy =
            ApplicationPointer(
                mode.copy(sgr = false),
                0,
                0,
                10f,
                { true },
                { _, _ -> true },
                { x, y ->
                    assertEquals(0, x)
                    assertEquals(0, y)
                },
            )
        assertTrue(legacy.drag(500, 500))
        legacy.cancel()
    }

    @Test
    fun fractionalWheelRouteRemainsPressOnlyWithNoReleaseOrFling() {
        val reports = mutableListOf<String>()
        val pointer =
            ApplicationPointer(
                mode,
                3,
                4,
                10f,
                { true },
                { b, _ ->
                    reports += b.decodeToString()
                    true
                },
                { _, _ -> error("wheel is not a button press") },
            )
        assertTrue(pointer.scroll(5f))
        assertTrue(pointer.scroll(5f))
        assertTrue(pointer.scroll(-10f))
        pointer.cancel()
        assertEquals(listOf("\u001b[<64;4;5M", "\u001b[<65;4;5M"), reports)
    }
}
