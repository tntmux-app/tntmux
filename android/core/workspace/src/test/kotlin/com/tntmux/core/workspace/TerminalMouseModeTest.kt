package com.tntmux.core.workspace

import com.tntmux.core.input.BracketedPasteModeTracker
import com.tntmux.core.input.TerminalMouseMode
import com.tntmux.core.input.TerminalMouseTracking
import com.tntmux.core.input.encodeMouseWheel
import com.tntmux.ffi.MouseMode
import com.tntmux.ffi.MouseTracking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalMouseModeTest {
    private val sgr = TerminalMouseMode(TerminalMouseTracking.DRAG, sgr = true)

    @Test
    fun snapshotModesAndAllTrackingTransitionsFollowTheApplication() {
        assertEquals(TerminalMouseMode(), null.toTerminalMouseMode())
        for (tracking in MouseTracking.entries) {
            assertEquals(
                TerminalMouseMode(TerminalMouseTracking.valueOf(tracking.name), sgr = true),
                MouseMode(tracking, true, false).toTerminalMouseMode(),
            )
        }
        val tracker =
            BracketedPasteModeTracker(
                MouseMode(MouseTracking.MOTION, true, true).toTerminalMouseMode(),
            )
        assertEquals(TerminalMouseMode(TerminalMouseTracking.MOTION, true, true), tracker.mouseMode)
        for ((code, tracking) in
            listOf(
                1000 to TerminalMouseTracking.PRESS,
                1002 to TerminalMouseTracking.DRAG,
                1003 to TerminalMouseTracking.MOTION,
            )) {
            tracker.accept("\u001b[?$code;1005;1006;2004h".encodeToByteArray())
            assertEquals(TerminalMouseMode(tracking, true, true), tracker.mouseMode)
            assertTrue(tracker.useBracketedPaste)
            tracker.accept("\u001b[?1006l".encodeToByteArray())
            assertEquals(TerminalMouseMode(tracking, false, true), tracker.mouseMode)
            tracker.accept("\u001b[?$code;1005;2004l".encodeToByteArray())
            assertEquals(TerminalMouseMode(), tracker.mouseMode)
            assertFalse(tracker.useBracketedPaste)
        }
        tracker.accept("\u001b[?1001h".encodeToByteArray())
        assertEquals(TerminalMouseTracking.OFF, tracker.mouseMode.tracking)
        tracker.accept("\u001b[?1000h\u001b[?1001l".encodeToByteArray())
        assertEquals(TerminalMouseTracking.OFF, tracker.mouseMode.tracking)
        tracker.accept("\u001b[?1000;1001h".encodeToByteArray())
        assertEquals(TerminalMouseTracking.PRESS, tracker.mouseMode.tracking)
        tracker.accept("\u001b[?1001;1003h".encodeToByteArray())
        assertEquals(TerminalMouseTracking.MOTION, tracker.mouseMode.tracking)
    }

    @Test
    fun ownerChecksModeRevisionWriteGenerationResourceAndClosureBeforeInput() {
        val owner = TerminalResourceOwner<Any> {}
        owner.activateWriteGeneration(41)
        val first = Any()
        owner.publish(TerminalOwnedBaseline(first, BracketedPasteModeTracker(sgr)))
        val bytes = encodeMouseWheel(sgr, 0, 0, 1)
        val initial = owner.mouseScrollState
        val sent = mutableListOf<ByteArray>()
        assertTrue(owner.dispatchMouse(first, initial, bytes, sent::add))
        assertFalse(owner.dispatchMouse(Any(), initial, bytes, sent::add))
        assertFalse(owner.dispatchMouse(first, initial, byteArrayOf(), sent::add))
        owner.write("\u001b[?1000l\u001b[?1002h".encodeToByteArray(), 41) { _, _ -> }
        assertEquals(initial.mode, owner.mouseScrollState.mode)
        assertFalse(owner.dispatchMouse(first, initial, bytes, sent::add))
        val current = owner.mouseScrollState
        owner.activateWriteGeneration(42)
        assertFalse(owner.dispatchMouse(first, current, bytes, sent::add))
        assertTrue(owner.dispatchMouse(first, owner.mouseScrollState, bytes, sent::add))
        owner.publish(TerminalOwnedBaseline(Any(), BracketedPasteModeTracker(sgr)))
        assertFalse(owner.dispatchMouse(first, owner.mouseScrollState, bytes, sent::add))
        owner.close()
        assertFalse(owner.dispatchMouse(first, owner.mouseScrollState, bytes, sent::add))
        assertEquals(2, sent.size)
    }

    @Test
    fun prepareTerminalBaselineSeedsBracketedPasteFromSnapshotOrDefaultsEnabled() {
        fun baselineFor(
            bracketedPaste: Boolean?,
            deltas: ByteArray = byteArrayOf(),
        ): TerminalOwnedBaseline<Any> =
            prepareTerminalBaseline(
                pane =
                    com.tntmux.ffi.PaneSnapshot(
                        id = 1u,
                        x = 0u,
                        y = 0u,
                        width = 80u,
                        height = 24u,
                        paused = false,
                        seedRows = listOf("prompt".encodeToByteArray()),
                        deltas = deltas,
                        bracketedPaste = bracketedPaste,
                    ),
                create = { _, _ -> Any() },
                write = { _, _ -> },
                close = {},
            )

        assertFalse(baselineFor(false).pasteModeTracker.useBracketedPaste)
        assertTrue(baselineFor(true).pasteModeTracker.useBracketedPaste)
        assertTrue(baselineFor(null).pasteModeTracker.useBracketedPaste)
        assertTrue(
            baselineFor(false, "\u001b[?2004h".encodeToByteArray())
                .pasteModeTracker
                .useBracketedPaste,
        )
        assertFalse(
            baselineFor(true, "\u001b[?2004l".encodeToByteArray())
                .pasteModeTracker
                .useBracketedPaste,
        )
        assertFalse(
            baselineFor(true, "\u001bc".encodeToByteArray()).pasteModeTracker.useBracketedPaste,
        )
    }
}
