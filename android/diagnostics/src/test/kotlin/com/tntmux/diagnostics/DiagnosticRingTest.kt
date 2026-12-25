package com.tntmux.diagnostics

import com.tntmux.core.workspace.PasteRequestResult
import com.tntmux.core.workspace.ReseedReason
import com.tntmux.ffi.CloseReason
import com.tntmux.terminal.termlib.SOFT_KEYBOARD_HIDE
import com.tntmux.terminal.termlib.SOFT_KEYBOARD_SHOW
import com.tntmux.terminal.termlib.SOFT_KEYBOARD_TEARDOWN
import com.tntmux.terminal.termlib.TerminalBreadcrumb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticRingTest {
    @Test
    fun ringWrapsInChronologicalOrderAndTracksDroppedCount() {
        var now = 0L
        val ring = DiagnosticRing(capacity = 4, elapsedMs = { now }, salt = 0x12345678)
        assertEquals(emptyList<String>(), ring.formatSnapshot().lines)
        assertEquals(0L, ring.formatSnapshot().dropped)
        assertEquals(-1, ring.lastCode())

        for (i in 0 until 6) {
            now = i * 100L + 5L
            ring.record(BreadcrumbCode.ACTIVITY_STOP, arg0 = i)
        }
        assertEquals(BreadcrumbCode.ACTIVITY_STOP.ordinal, ring.lastCode())
        val snap = ring.formatSnapshot()
        assertEquals(2L, snap.dropped)
        assertEquals(
            listOf(
                "+0.205s activity.stop config=2",
                "+0.305s activity.stop config=3",
                "+0.405s activity.stop config=4",
                "+0.505s activity.stop config=5",
            ),
            snap.lines,
        )
        assertEquals(
            listOf("+0.405s activity.stop config=4", "+0.505s activity.stop config=5"),
            ring.formatSnapshot(limit = 2).lines,
        )
        assertEquals(emptyList<String>(), ring.formatSnapshot(limit = 0).lines)
    }

    @Test
    fun entityHashesAreSaltedStableNonZeroAndNeverLeakRawIdentifiers() {
        val ringA = DiagnosticRing(capacity = 8, elapsedMs = { 50L }, salt = 0x11111111)
        val ringB = DiagnosticRing(capacity = 8, elapsedMs = { 50L }, salt = 0x22222222)
        val secretTile = "prod-db-host-secret-tile"
        ringA.record(BreadcrumbCode.TILE_OPEN, entityId = secretTile)
        ringA.record(BreadcrumbCode.TILE_CLOSE, entityId = secretTile)
        ringA.record(BreadcrumbCode.ACTIVITY_START, entityId = null)
        ringB.record(BreadcrumbCode.TILE_OPEN, entityId = secretTile)

        val linesA = ringA.formatSnapshot().lines
        val linesB = ringB.formatSnapshot().lines
        assertTrue(linesA.none { secretTile in it })
        assertTrue(Regex("""\+0\.050s tile\.open e=[0-9a-f]{8}""").matches(linesA[0]))
        val hashOpen = linesA[0].substringAfter("e=")
        val hashClose = linesA[1].substringAfter("e=")
        val hashOtherSalt = linesB[0].substringAfter("e=")
        assertNotEquals("00000000", hashOpen)
        assertEquals(hashOpen, hashClose)
        assertNotEquals(hashOpen, hashOtherSalt)
        assertEquals("+0.050s activity.start", linesA[2])
    }

    @Test
    fun everyBreadcrumbCodeAndLengthBucketFormatsWithFixedLabels() {
        var now = 1_005L
        val ring = DiagnosticRing(capacity = 64, elapsedMs = { now }, salt = 0x0badf00d)
        ring.record(BreadcrumbCode.ACTIVITY_START)
        ring.record(BreadcrumbCode.ACTIVITY_STOP, arg0 = 1)
        ring.record(BreadcrumbCode.DESKTOP_SHOWN, arg0 = 1)
        ring.record(BreadcrumbCode.SERVICE_START, arg0 = serviceStartCauseCode("start"))
        ring.record(BreadcrumbCode.SERVICE_START, arg0 = serviceStartCauseCode("exit-action"))
        ring.record(BreadcrumbCode.SERVICE_START, arg0 = serviceStartCauseCode("sticky-restart"))
        ring.record(BreadcrumbCode.SERVICE_START, arg0 = serviceStartCauseCode("stale-start"))
        ring.record(BreadcrumbCode.SERVICE_START, arg0 = serviceStartCauseCode("other"))
        ring.record(BreadcrumbCode.SERVICE_START, arg0 = serviceStartCauseCode("unrecognized"))
        ring.record(BreadcrumbCode.SERVICE_RESTORE_START)
        ring.record(BreadcrumbCode.SERVICE_RESTORE_END, arg0 = 1)
        ring.record(BreadcrumbCode.SERVICE_STOP_IDLE)
        ring.record(BreadcrumbCode.WORKSPACE_FOREGROUND)
        ring.record(BreadcrumbCode.WORKSPACE_BACKGROUND, arg0 = 1)
        ring.record(BreadcrumbCode.WORKSPACE_EXIT)
        ring.record(BreadcrumbCode.NETWORK_CHANGE, arg0 = 1, arg1 = 1)
        ring.record(BreadcrumbCode.RECOVERY_ATTEMPT, arg0 = 2, entityId = "host-1")
        ring.record(BreadcrumbCode.RECOVERY_RESULT, arg0 = RECOVERY_OUTCOME_LIVE)
        ring.record(BreadcrumbCode.RECOVERY_RESULT, arg0 = RECOVERY_OUTCOME_RETRY)
        ring.record(BreadcrumbCode.RECOVERY_RESULT, arg0 = RECOVERY_OUTCOME_ATTENTION)
        ring.record(BreadcrumbCode.RECOVERY_RESULT, arg0 = 99)
        ring.record(BreadcrumbCode.TILE_OPEN, entityId = "tile-a")
        ring.record(BreadcrumbCode.TILE_CLOSE, entityId = "tile-a")
        ring.record(BreadcrumbCode.TILE_VISIBILITY, arg0 = 1, arg1 = 1, entityId = "tile-a")
        ring.record(BreadcrumbCode.TILE_PRESENTATION, arg0 = 2, arg1 = 1, entityId = "tile-a")
        ring.record(BreadcrumbCode.TILE_LIVE, arg0 = 0, arg1 = 1, entityId = "tile-a")
        ring.record(
            BreadcrumbCode.TILE_RESEED,
            arg0 = ReseedReason.RECONNECT.ordinal,
            arg1 = lengthBucket(500L),
            entityId = "tile-a",
        )
        ring.record(
            BreadcrumbCode.TILE_DISCONNECTED,
            arg0 = CloseReason.TRANSPORT_LOST.ordinal,
            entityId = "tile-a",
        )
        ring.record(BreadcrumbCode.IME_VISIBLE, arg0 = 1, arg1 = 840)
        ring.record(BreadcrumbCode.IME_SUGGESTIONS, arg0 = 1)
        ring.record(BreadcrumbCode.IME_END_COMPOSITION, arg0 = 1)
        ring.record(BreadcrumbCode.IME_EDITOR_MODE, arg0 = 1)
        ring.record(BreadcrumbCode.IME_SOFT_KEYBOARD, arg0 = SOFT_KEYBOARD_SHOW, arg1 = 0)
        ring.record(BreadcrumbCode.IME_SOFT_KEYBOARD, arg0 = SOFT_KEYBOARD_HIDE, arg1 = 1)
        ring.record(BreadcrumbCode.IME_SOFT_KEYBOARD, arg0 = SOFT_KEYBOARD_TEARDOWN, arg1 = 0)
        ring.record(BreadcrumbCode.IME_SOFT_KEYBOARD, arg0 = 99, arg1 = 0)
        ring.record(BreadcrumbCode.WINDOW_FOCUS, arg0 = 1, arg1 = 1)
        ring.record(BreadcrumbCode.SURFACE_CREATED, arg0 = 3)
        ring.record(BreadcrumbCode.SURFACE_DESTROYED, arg0 = 4)
        ring.record(BreadcrumbCode.PRESENTATION_SUSPENDED)
        ring.record(BreadcrumbCode.PRESENTATION_RESUMED)
        ring.record(BreadcrumbCode.SELECTION_START, arg0 = 1, entityId = "tile-a")
        ring.record(BreadcrumbCode.SELECTION_CLEAR, entityId = "tile-a")
        ring.record(BreadcrumbCode.SELECTION_COPY, arg0 = lengthBucket(120L), entityId = "tile-a")
        ring.record(
            BreadcrumbCode.SELECTION_PASTE,
            arg0 = PasteRequestResult.QUEUED.ordinal,
            entityId = "tile-a",
        )
        ring.record(
            BreadcrumbCode.SELECTION_SHARE,
            arg0 = lengthBucket(99_999L),
            entityId = "tile-a",
        )

        val lines = ring.formatSnapshot().lines
        assertEquals(46, lines.size)
        assertTrue(lines.any { it.contains("activity.stop config=1") })
        assertTrue(lines.any { it.contains("service.start cause=start") })
        assertTrue(lines.any { it.contains("service.start cause=exit-action") })
        assertTrue(lines.any { it.contains("service.start cause=sticky-restart") })
        assertTrue(lines.any { it.contains("service.start cause=stale-start") })
        assertTrue(lines.any { it.contains("service.start cause=other") })
        assertTrue(lines.any { it.contains("recovery.result outcome=live") })
        assertTrue(lines.any { it.contains("recovery.result outcome=retry") })
        assertTrue(lines.any { it.contains("recovery.result outcome=attention") })
        assertTrue(lines.any { it.contains("tile.reseed reason=reconnect bytes=256..1023") })
        assertTrue(lines.any { it.contains("tile.disconnected reason=transport_lost") })
        assertTrue(lines.any { it.contains("ime.soft_keyboard action=show dismissing=0") })
        assertTrue(lines.any { it.contains("ime.soft_keyboard action=hide dismissing=1") })
        assertTrue(lines.any { it.contains("ime.soft_keyboard action=teardown dismissing=0") })
        assertTrue(lines.any { it.contains("selection.copy len=64..255") })
        assertTrue(lines.any { it.contains("selection.paste result=queued") })
        assertTrue(lines.any { it.contains("selection.share len=65536+") })

        // Verify all coarse length buckets and TerminalBreadcrumb mappings.
        assertEquals(
            listOf(0, 1, 2, 3, 4, 5, 6, 7),
            listOf(0L, 1L, 16L, 64L, 256L, 1_024L, 4_096L, 65_536L).map(::lengthBucket),
        )
        for (tb in TerminalBreadcrumb.entries) {
            assertFalse(tb.toBreadcrumbCode().label.isBlank())
        }
    }
}
