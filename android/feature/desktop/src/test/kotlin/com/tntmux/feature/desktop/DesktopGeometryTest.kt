package com.tntmux.feature.desktop

import com.tntmux.core.model.CollectionCodec
import com.tntmux.core.model.CollectionDocument
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.raised
import com.tntmux.core.model.withTileBounds
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.core.testing.wide
import com.tntmux.terminal.termlib.TerminalCursorContext
import com.tntmux.terminal.termlib.TerminalFollowCell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DesktopGeometryTest {
    @Test
    fun chromeOriginsCancelMixedGesturesButNeverBlockThreeFingerDesktopCapture() {
        // A title strip and a 48 px grip square in the bottom-right corner.
        val rects = listOf("a" to PixelRect(20, 40, 320, 240))
        fun target(x: Float, y: Float) = desktopTarget(rects, x, y, 32f, 48f, "a")
        assertEquals(DesktopTarget("a", DesktopChrome.TITLE), target(100f, 50f))
        assertEquals(DesktopTarget("a", DesktopChrome.GRIP), target(330f, 270f))
        assertEquals(DesktopTarget("a", DesktopChrome.GRIP), target(292f, 232f))
        assertEquals(DesktopTarget("a"), target(291f, 270f))
        assertEquals(DesktopTarget("a"), target(100f, 270f))
        assertEquals(DesktopTarget("a"), target(330f, 100f))
        assertEquals(DesktopTarget(null), target(340f, 100f))
        assertEquals(
            "No grip without a grip size",
            DesktopTarget("a"),
            desktopTarget(rects, 339f, 279f, 32f, 0f, "a"),
        )
        // Nor on an unfocused tile: its corner is its body, so a tap or drag there is on the body.
        for (focus in listOf("b", null)) assertEquals(
            DesktopTarget("a"),
            desktopTarget(rects, 330f, 270f, 32f, 48f, focus),
        )
        val gate = DesktopGestureGate("a")
        assertEquals(
            DesktopGestureMode.TERMINAL,
            gate.observe(listOf(1L to "a"), false, setOf(1)).mode,
        )
        assertEquals(
            DesktopGestureMode.BLOCKED,
            gate.observe(listOf(1L to "a", 2L to "a"), true, emptySet()).mode,
        )
        assertEquals(
            DesktopGestureMode.BLOCKED,
            gate.observe(listOf(1L to "a"), false, emptySet()).mode,
        )
        assertEquals(
            DesktopGestureMode.DESKTOP,
            gate.observe(listOf(1L to "a", 2L to "a", 3L to "a"), true, emptySet()).mode,
        )
        assertNull(gate.observe(emptyList(), false, emptySet()).focusTile)
        // Only a lead finger's chrome blocks: a second finger on the focused tile's own title
        // leaves the touch the terminal's,
        // whose pinch is the desktop's zoom, and one on another tile's title makes it the desktop's
        // at once.
        val second = DesktopGestureGate("a")
        second.observe(listOf(1L to "a"), false, emptySet())
        assertEquals(
            DesktopGestureMode.TERMINAL,
            second.observe(listOf(1L to "a", 2L to "a"), false, setOf(2)).mode,
        )
        val other = DesktopGestureGate("a")
        other.observe(listOf(1L to "a"), false, emptySet())
        assertEquals(
            DesktopGestureMode.DESKTOP,
            other.observe(listOf(1L to "a", 2L to "b"), false, setOf(2)).mode,
        )
        val moved = DesktopGestureGate("a")
        moved.observe(listOf(1L to "a"), false, emptySet())
        moved.observe(
            listOf(1L to "a"),
            true,
            setOf(1),
        ) // Moving into chrome never changes its origin.
        assertEquals(
            DesktopGestureMode.TERMINAL,
            moved.observe(listOf(1L to "a", 2L to "a"), true, emptySet()).mode,
        )
        for (focus in listOf(null, "b")) {
            val desktop = DesktopGestureGate(focus)
            desktop.observe(listOf(1L to "a"), false, setOf(1))
            assertEquals(
                DesktopGestureMode.DESKTOP,
                desktop.observe(listOf(1L to "a", 2L to "a"), false, setOf(1, 2)).mode,
            )
        }
    }

    @Test
    fun unfocusedChromeActsOnFirstTouchAndGripsBelongToTheDesktop() {
        // Back to front: b lies over a's corner, so a's grip there is hidden; b's grip is on top.
        // Only the focused tile has one.
        val rects = listOf("a" to PixelRect(0, 0, 200, 200), "b" to PixelRect(180, 180, 200, 200))
        fun target(x: Float, y: Float, focus: String? = "b") =
            desktopTarget(rects, x, y, 32f, 48f, focus)
        assertEquals(DesktopTarget("b", DesktopChrome.TITLE), target(195f, 190f))
        assertEquals(DesktopTarget("b", DesktopChrome.GRIP), target(370f, 370f))
        assertEquals("Unfocused a's corner is its body", DesktopTarget("a"), target(170f, 170f))
        assertEquals(
            "A's uncovered grip works once it's focused",
            DesktopTarget("a", DesktopChrome.GRIP),
            target(170f, 170f, "a"),
        )
        assertEquals(DesktopTarget("b"), target(370f, 370f, "a"))
        assertEquals(DesktopTarget("b"), target(370f, 370f, null))
        // Within a tile's columns but above or below it is the bare desktop.
        assertEquals(DesktopTarget(null), target(100f, -1f))
        assertEquals(DesktopTarget(null), target(370f, 380f))
        // An unfocused title's buttons act on the first touch, which also focuses its tile.
        val chrome = DesktopGestureGate("a")
        assertEquals(
            DesktopGestureMode.CHROME,
            chrome.observe(listOf(1L to "b"), false, setOf(1)).mode,
        )
        assertEquals("b", chrome.observe(emptyList(), false, emptySet()).focusTile)
        // A drag there pans the desktop instead, and a second finger too.
        for ((moved, fingers) in
            listOf(true to listOf(1L to "b"), false to listOf(1L to "b", 2L to "b"))) {
            val pan = DesktopGestureGate("a")
            pan.observe(listOf(1L to "b"), false, setOf(1))
            assertEquals(DesktopGestureMode.DESKTOP, pan.observe(fingers, moved, emptySet()).mode)
            assertNull(pan.observe(emptyList(), false, emptySet()).focusTile)
        }
        // The focused tile's own title is still its terminal's.
        assertEquals(
            DesktopGestureMode.TERMINAL,
            DesktopGestureGate("a").observe(listOf(1L to "a"), false, setOf(1)).mode,
        )
        // The focused tile's grip takes its touch for a resize; a tap on it changes no focus.
        val grip = DesktopGestureGate("b")
        assertEquals(
            DesktopGestureMode.GRIP,
            grip.observe(listOf(1L to "b"), false, emptySet(), setOf(1)).mode,
        )
        assertEquals(
            DesktopGestureMode.GRIP,
            grip.observe(listOf(1L to "b"), true, emptySet()).mode,
        )
        assertNull(
            DesktopGestureGate("b")
                .also {
                    it.observe(listOf(1L to "b"), false, emptySet(), setOf(1))
                }
                .observe(emptyList(), false, emptySet())
                .focusTile,
        )
        assertNull(
            "A dragged grip is a resize, not a tap",
            grip.observe(emptyList(), false, emptySet()).focusTile,
        )
        // An unfocused tile's corner is its body: a tap there focuses it, and a drag pans the
        // desktop.
        val corner = DesktopGestureGate("a")
        assertEquals(
            DesktopGestureMode.FOCUS_ONLY,
            corner.observe(listOf(1L to "b"), false, emptySet(), emptySet()).mode,
        )
        assertEquals("b", corner.observe(emptyList(), false, emptySet()).focusTile)
        val dragged = DesktopGestureGate("a")
        dragged.observe(listOf(1L to "b"), false, emptySet(), emptySet())
        assertEquals(
            DesktopGestureMode.DESKTOP,
            dragged.observe(listOf(1L to "b"), true, emptySet(), emptySet()).mode,
        )
        // A second finger blocks the resize; a third is desktop navigation.
        val blocked = DesktopGestureGate("a")
        blocked.observe(listOf(1L to "a"), false, emptySet(), setOf(1))
        assertEquals(
            DesktopGestureMode.BLOCKED,
            blocked.observe(listOf(1L to "a", 2L to "b"), false, emptySet()).mode,
        )
        assertEquals(
            DesktopGestureMode.DESKTOP,
            blocked.observe(listOf(1L to "a", 2L to "b", 3L to null), false, emptySet()).mode,
        )
    }

    @Test
    fun gestureCaptureIsLatchedUntilAllFingersUpAndNeverBecomesGridPinch() {
        val gate = DesktopGestureGate("a")
        assertEquals(
            DesktopGestureMode.TERMINAL,
            gate.observe(listOf(1L to "a"), moved = false, chrome = emptySet()).mode,
        )
        assertEquals(
            DesktopGestureMode.TERMINAL,
            gate.observe(listOf(1L to "a", 2L to "a"), moved = false, chrome = emptySet()).mode,
        )
        val capture =
            gate.observe(
                listOf(1L to "a", 2L to "a", 3L to "b"),
                moved = false,
                chrome = emptySet(),
            )
        assertEquals(DesktopGestureMode.DESKTOP, capture.mode)
        assertTrue(capture.captureStarted)
        assertEquals(
            DesktopGestureMode.DESKTOP,
            gate.observe(listOf(1L to "a", 2L to "a"), moved = false, chrome = emptySet()).mode,
        )
        assertFalse(
            gate.observe(listOf(1L to "a"), moved = false, chrome = emptySet()).captureStarted,
        )
        assertEquals(
            DesktopGestureMode.DESKTOP,
            gate.observe(emptyList(), moved = false, chrome = emptySet()).mode,
        )
        val next = DesktopGestureGate("a")
        assertEquals(
            DesktopGestureMode.TERMINAL,
            next.observe(listOf(1L to "a", 2L to "a"), moved = false, chrome = emptySet()).mode,
        )
        // A pinch on the focused terminal is the desktop's from the next event, until all are up.
        next.take()
        val taken = next.observe(listOf(1L to "a", 2L to "a"), moved = true, chrome = emptySet())
        assertEquals(DesktopGestureMode.DESKTOP, taken.mode)
        assertTrue(taken.captureStarted)
        assertFalse(
            next.observe(listOf(1L to "a"), moved = true, chrome = emptySet()).captureStarted,
        )
        assertEquals(
            DesktopGestureMode.DESKTOP,
            next.observe(emptyList(), moved = false, chrome = emptySet()).mode,
        )
    }

    @Test
    fun gestureOwnershipUsesInitialTileAndFocusOnlyCannotLeakInput() {
        val gate = DesktopGestureGate("a")
        val focus = gate.observe(listOf(1L to "b"), moved = false, chrome = emptySet())
        assertNull(focus.focusTile)
        assertEquals(DesktopGestureMode.FOCUS_ONLY, focus.mode)
        assertNull(gate.observe(listOf(1L to "b"), moved = false, chrome = emptySet()).focusTile)
        assertEquals("b", gate.observe(emptyList(), moved = false, chrome = emptySet()).focusTile)
        // Fingers from the focused terminal and another tile are the desktop's, never the
        // terminal's: a pinch zooms.
        val cross = DesktopGestureGate("a")
        cross.observe(listOf(1L to "a"), moved = false, chrome = emptySet())
        assertTrue(
            cross
                .observe(listOf(1L to "b", 2L to "b"), moved = false, chrome = emptySet())
                .captureStarted,
        )
        assertEquals(
            DesktopGestureMode.DESKTOP,
            cross.observe(listOf(2L to "a"), moved = false, chrome = emptySet()).mode,
        )
        assertEquals(
            DesktopGestureMode.DESKTOP,
            cross
                .observe(
                    listOf(1L to "b", 2L to "b", 3L to "b"),
                    moved = false,
                    chrome = emptySet(),
                )
                .mode,
        )
        val background = DesktopGestureGate("a")
        assertEquals(
            DesktopGestureMode.FOCUS_ONLY,
            background.observe(listOf(1L to null), moved = false, chrome = emptySet()).mode,
        )
        assertTrue(background.clearsFocus())
        assertEquals(
            DesktopGestureMode.DESKTOP,
            background
                .observe(listOf(1L to "a", 2L to "a"), moved = false, chrome = emptySet())
                .mode,
        )
        assertFalse(background.clearsFocus())
        val nav = DesktopGestureGate(null)
        assertEquals(
            DesktopGestureMode.FOCUS_ONLY,
            nav.observe(listOf(1L to "b"), moved = false, chrome = emptySet()).mode,
        )
        val drag = nav.observe(listOf(1L to "b"), moved = true, chrome = emptySet())
        assertEquals(DesktopGestureMode.DESKTOP, drag.mode)
        assertTrue(drag.captureStarted)
        assertNull(drag.focusTile)
        assertNull(nav.observe(emptyList(), moved = false, chrome = emptySet()).focusTile)
        assertEquals(
            DesktopGestureMode.TERMINAL,
            DesktopGestureGate(null).observe(emptyList(), moved = false, chrome = emptySet()).mode,
        )
    }

    @Test
    fun logicalRectanglesAllowNegativeSpaceAndClampOnlySizeAndNumericLimits() {
        val rect = TileRect(-20f, -30f, 160f, 120f)
        val bounds = listOf("tile" to rect.desktopPixels(DesktopViewport(), density = 1f))
        fun hit(x: Float, y: Float) =
            desktopTarget(bounds, x, y, bar = 0f, grip = 0f, focused = null).tileId
        assertEquals("tile", hit(-20f, -30f))
        assertEquals("tile", hit(139f, 89f))
        assertNull(hit(-21f, 0f))
        assertNull(hit(0f, -31f))
        assertNull(hit(140f, 0f))
        assertNull(hit(0f, 90f))
        assertEquals(TileRect(10f, 20f, 160f, 120f), rect.moved(30f, 50f))
        assertEquals(rect, rect.resized(-1000f, -1000f))
        assertEquals(TileRect(-20f, -30f, 200f, 180f), rect.resized(40f, 60f))
        assertEquals(
            TileRect(1_000_000f, -1_000_000f, 160f, 120f),
            rect.moved(Float.MAX_VALUE, -Float.MAX_VALUE),
        )
        assertEquals(
            TileRect(-20f, -30f, 100_000f, 100_000f),
            rect.resized(Float.MAX_VALUE, Float.MAX_VALUE),
        )
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) { TileRect(x = bad) }
            assertThrows(IllegalArgumentException::class.java) { TileRect(y = bad) }
            assertThrows(IllegalArgumentException::class.java) { TileRect(width = bad) }
            assertThrows(IllegalArgumentException::class.java) { TileRect(height = bad) }
        }
        for (bad in listOf(-1_000_001f, 1_000_001f)) {
            assertThrows(IllegalArgumentException::class.java) { TileRect(x = bad) }
            assertThrows(IllegalArgumentException::class.java) { TileRect(y = bad) }
        }
        for (bad in listOf(159f, 100_001f)) assertThrows(IllegalArgumentException::class.java) {
            TileRect(width = bad)
        }
        for (bad in listOf(119f, 100_001f)) assertThrows(IllegalArgumentException::class.java) {
            TileRect(height = bad)
        }
    }

    @Test
    fun focusChangesOnlyForCompletedTapsAndDesktopDragsCannotRetarget() {
        val background = DesktopGestureGate("a")
        assertEquals(
            DesktopGestureMode.FOCUS_ONLY,
            background.observe(listOf(1L to null), moved = false, chrome = emptySet()).mode,
        )
        assertNull(background.observe(emptyList(), moved = false, chrome = emptySet()).focusTile)
        assertTrue(background.clearsFocus())
        val inactive = DesktopGestureGate("a")
        inactive.observe(listOf(1L to "b"), moved = false, chrome = emptySet())
        assertEquals(
            DesktopGestureMode.DESKTOP,
            inactive.observe(listOf(1L to "a"), moved = true, chrome = emptySet()).mode,
        )
        assertNull(inactive.observe(emptyList(), moved = false, chrome = emptySet()).focusTile)
        assertFalse(inactive.clearsFocus())
        val unfocused = DesktopGestureGate(null)
        assertFalse(unfocused.clearsFocus())
        unfocused.observe(listOf(1L to "b"), moved = false, chrome = emptySet())
        assertEquals(
            "b",
            unfocused.observe(emptyList(), moved = false, chrome = emptySet()).focusTile,
        )
        assertFalse(unfocused.clearsFocus())
        val focused = DesktopGestureGate("a")
        focused.observe(listOf(1L to "a"), moved = false, chrome = emptySet())
        assertNull(focused.observe(emptyList(), moved = false, chrome = emptySet()).focusTile)
        assertFalse(focused.clearsFocus())
        val zoom = DesktopGestureGate(null)
        assertEquals(
            DesktopGestureMode.FOCUS_ONLY,
            zoom.observe(listOf(1L to "b", 2L to "a"), moved = false, chrome = emptySet()).mode,
        )
        assertEquals(
            DesktopGestureMode.DESKTOP,
            zoom.observe(listOf(1L to "b", 2L to "a"), moved = false, chrome = emptySet()).mode,
        )
        assertNull(zoom.observe(emptyList(), moved = false, chrome = emptySet()).focusTile)
    }

    @Test
    fun fitUsesActualUnionAndPanZoomPreserveTheCentroidWorldPoint() {
        val a = TileRect(-100f, -200f, 200f, 200f)
        val b = TileRect(100f, 0f, 200f, 200f)
        assertEquals(
            DesktopViewport(-100f, -200f, .5f),
            DesktopViewport.fit(listOf(a, b), 200f, 400f),
        )
        assertEquals(
            DesktopViewport(-100f, -200f, .25f),
            DesktopViewport.fit(listOf(a, b), 200f, 100f),
        )
        assertEquals(DesktopViewport(100f, 0f, 1f), DesktopViewport.fit(listOf(b), 200f, 200f))
        assertEquals(DesktopViewport(), DesktopViewport.fit(emptyList(), 100f, 100f))
        assertEquals(DesktopViewport(), DesktopViewport.fit(listOf(a), 0f, 100f))
        assertEquals(DesktopViewport(), DesktopViewport.fit(listOf(a), 100f, 0f))
        assertEquals(.05f, DesktopViewport.fit(listOf(a), 1f, 1f).zoom, 0f)
        assertEquals(8f, DesktopViewport.fit(listOf(a), 100_000f, 100_000f).zoom, 0f)
        val camera = DesktopViewport(-40f, 80f, .5f)
        assertEquals(DesktopViewport(-60f, 40f, .5f), camera.transformed(10f, 20f, 100f, 200f, 1f))
        val next = camera.transformed(10f, 20f, 100f, 200f, 2f)
        assertEquals(camera.x + 90f / camera.zoom, next.x + 100f / next.zoom, .001f)
        assertEquals(camera.y + 180f / camera.zoom, next.y + 200f / next.zoom, .001f)
        assertEquals(8f, camera.transformed(0f, 0f, 0f, 0f, 100f).zoom, 0f)
        assertEquals(.05f, camera.transformed(0f, 0f, 0f, 0f, .001f).zoom, 0f)
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) { DesktopViewport(x = bad) }
            assertThrows(IllegalArgumentException::class.java) { DesktopViewport(y = bad) }
            assertThrows(IllegalArgumentException::class.java) { DesktopViewport(zoom = bad) }
            assertThrows(IllegalArgumentException::class.java) {
                camera.transformed(bad, 0f, 0f, 0f, 1f)
            }
            assertThrows(IllegalArgumentException::class.java) {
                camera.transformed(0f, bad, 0f, 0f, 1f)
            }
            assertThrows(IllegalArgumentException::class.java) {
                camera.transformed(0f, 0f, bad, 0f, 1f)
            }
            assertThrows(IllegalArgumentException::class.java) {
                camera.transformed(0f, 0f, 0f, bad, 1f)
            }
        }
        for (bad in listOf(0f, -1f, Float.NaN, .01f, 9f)) assertThrows(
            IllegalArgumentException::class.java,
        ) {
            DesktopViewport(zoom = bad)
        }
        for (bad in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) assertThrows(
            IllegalArgumentException::class.java,
        ) {
            camera.transformed(0f, 0f, 0f, 0f, bad)
        }
    }

    @Test
    fun aTypedCursorOutOfViewMovesTheCameraToIt() {
        // The view follows the cursor while typing. A 400 by 300 px desktop at 2 px per dp; the
        // cell is the cursor's whole word, in a tile of its own size.
        val camera = DesktopViewport(10f, 20f, 1f)
        fun follow(cell: PixelRect, from: DesktopViewport = camera, width: Int = 400) =
            from.followingContext(cell, cell, width, 300, 2f, cell, CursorFollowMode.CENTER)
        assertNull(follow(PixelRect(100, 100, 10, 20)))
        assertNull("at its edges, whole", follow(PixelRect(0, 0, 10, 20)))
        assertNull(follow(PixelRect(390, 280, 10, 20)))
        // Off a side, the cell centres across (pixels over zoom times density in dp): right, then
        // left at zoom 2.
        assertEquals(DesktopViewport(122.5f, 20f, 1f), follow(PixelRect(420, 100, 10, 20)))
        assertEquals(
            DesktopViewport(10f - 56.25f, 20f, 2f),
            follow(PixelRect(-30, 100, 10, 20), DesktopViewport(10f, 20f, 2f)),
        )
        assertEquals(
            "partly over the edge",
            DesktopViewport(108f, 20f, 1f),
            follow(PixelRect(391, 100, 10, 20)),
        )
        // Below or above, the view moves just far enough to show it.
        assertEquals("below", DesktopViewport(10f, 25f, 1f), follow(PixelRect(100, 290, 10, 20)))
        assertEquals(
            "and above",
            DesktopViewport(10f, 19.5f, 1f),
            follow(PixelRect(100, -1, 10, 15)),
        )
        // A cell wider than the desktop aligns its leading edge without changing zoom.
        assertEquals(camera.copy(x = 9.5f), follow(PixelRect(-1, 100, 10, 20), width = 8))
        assertEquals(camera.copy(x = 9.5f), follow(PixelRect(-1, 100, 10, 20), width = 9))
    }

    @Test
    fun followingKeepsTheTileVisibleAndReturnsLeftWithMinimalMovement() {
        val camera = DesktopViewport()
        val tile = PixelRect(-40, 100, 200, 300)
        val cell = PixelRect(-40, 380, 10, 20)
        fun follow(
            cursor: PixelRect,
            target: PixelRect,
            bounds: PixelRect,
            mode: CursorFollowMode,
            width: Int = 400,
            height: Int = 300,
        ) = camera.followingContext(cursor, target, width, height, 1f, bounds, mode)
        assertEquals(
            DesktopViewport(-40f, 100f),
            follow(cell, cell, tile, CursorFollowMode.MINIMAL),
        )
        // A line return shows the two columns of context before the cursor.
        val wide = PixelRect(-200, -100, 800, 600)
        assertEquals(
            DesktopViewport(-40f, 0f),
            follow(
                PixelRect(-20, 100, 10, 20),
                PixelRect(-40, 100, 30, 20),
                wide,
                CursorFollowMode.MINIMAL,
            ),
        )
        // Rightward typing centres across, and moves down just far enough.
        val below = PixelRect(570, 470, 10, 20)
        assertEquals(
            DesktopViewport(200f, 190f),
            follow(below, below, wide, CursorFollowMode.CENTER),
        )
        val zoomed = PixelRect(380, 0, 30, 20)
        assertEquals(
            DesktopViewport(48.75f, 0f, 2f),
            DesktopViewport(zoom = 2f)
                .followingContext(
                    zoomed,
                    zoomed,
                    400,
                    300,
                    2f,
                    PixelRect(0, 0, 800, 300),
                    CursorFollowMode.CENTER,
                ),
        )
        assertNull(follow(cell, cell, tile, CursorFollowMode.CENTER, width = 0))
        assertNull(follow(cell, cell, tile, CursorFollowMode.CENTER, height = 0))
        assertNull(
            follow(
                PixelRect(20, 20, 10, 20),
                PixelRect(0, 20, 30, 20),
                wide,
                CursorFollowMode.MINIMAL,
            ),
        )
        // Inconsistent/rounding bounds cannot override cursor visibility.
        val right = PixelRect(500, 20, 10, 20)
        assertEquals(
            DesktopViewport(110f, 0f),
            follow(right, right, PixelRect(0, 0, 100, 100), CursorFollowMode.CENTER),
        )
        val left = PixelRect(-10, 20, 10, 20)
        assertEquals(
            DesktopViewport(-10f, 0f),
            follow(left, left, PixelRect(1000, 0, 100, 100), CursorFollowMode.CENTER),
        )
    }

    @Test
    fun legacyCascadeMaterializesBeforeRaisingAndHitTestingUsesTopmostHalfOpenBounds() {
        val old = twoTileCollection().copy(focusedTileId = "a")
        val placed = old.withTileBounds()
        assertEquals(TileRect(), placed.tiles[0].bounds)
        assertEquals(TileRect(32f, 32f), placed.tiles[1].bounds)
        assertEquals(placed, placed.withTileBounds())
        val raised = old.raised("a")
        assertEquals(listOf("b", "a"), raised.tiles.map { it.id })
        assertEquals(placed.tiles.first(), raised.tiles.last())
        fun hit(tiles: List<SavedTile>, camera: DesktopViewport, x: Float, y: Float): String? {
            val bounds = tiles.map { it.id to it.bounds!!.desktopPixels(camera, density = 1f) }
            return desktopTarget(bounds, x, y, bar = 0f, grip = 0f, focused = null).tileId
        }
        assertEquals("b", hit(placed.tiles, DesktopViewport(), 40f, 40f))
        assertEquals("a", hit(raised.tiles, DesktopViewport(), 40f, 40f))
        assertEquals("b", hit(placed.tiles, DesktopViewport(-10f, -10f, 2f), 100f, 100f))
        assertNull(hit(placed.tiles, DesktopViewport(), 700f, 0f))
        assertNull(hit(emptyList(), DesktopViewport(), 0f, 0f))
        assertEquals("a", placed.copy(fullscreenTileId = "a").raised("a").fullscreenTileId)
        assertNull(placed.copy(fullscreenTileId = "b").raised("a").fullscreenTileId)
    }

    @Test
    fun desktopRecordsAndLegacyBindingsRoundTripWithoutChangingResumeOrGrids() {
        val legacy =
            CollectionDocument.decode(
                    CollectionCodec.encode(twoTileCollection().copy(autoResume = false)),
                )
                .layout
        assertEquals(twoTileCollection().copy(autoResume = false), legacy)
        assertEquals(
            "Restored collections remain equal hash keys, including an unset camera",
            twoTileCollection().copy(autoResume = false).hashCode(),
            legacy.hashCode(),
        )
        assertEquals(
            listOf(TileRect(), TileRect(32f, 32f)),
            legacy.withTileBounds().tiles.map { it.bounds },
        )
        val saved =
            legacy
                .withTileBounds()
                .copy(
                    fullscreenTileId = "b",
                    viewport = DesktopViewport(-40f, 60f, .7f),
                )
        val restored = CollectionDocument.decode(CollectionCodec.encode(saved)).layout
        assertEquals(saved, restored)
        assertEquals(
            "Restoring a camera preserves collection equality",
            saved.hashCode(),
            restored.hashCode(),
        )
        assertThrows(IllegalArgumentException::class.java) {
            CollectionCodec.encode(saved.copy(fullscreenTileId = "a"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CollectionCodec.encode(saved.copy(fullscreenTileId = "missing"))
        }
    }

    @Test
    fun aSelectionsHandleTakesAFingerOnAMarkAsOnTheTerminalBeneath() {
        assertEquals(DesktopTarget("a"), DesktopTarget("a", DesktopChrome.PAN).beneathMark())
        assertEquals(DesktopTarget("a"), DesktopTarget("a", DesktopChrome.GRIP).beneathMark())
        for (target in
            listOf(
                DesktopTarget("a"),
                DesktopTarget("a", DesktopChrome.TITLE),
                DesktopTarget(null),
            )) assertSame(target, target.beneathMark())
        assertEquals(setOf(DesktopChrome.GRIP, DesktopChrome.PAN), FIRST_TOUCH_CHROME)
    }

    @Test
    fun geometryRevealsContextWithMinimalMovementAndKeepsTileVisible() {
        val view = DesktopViewport()
        val tile = PixelRect(-150, 0, 800, 500)
        val cursor = PixelRect(20, 100, 10, 20)
        val word = PixelRect(-100, 100, 130, 20)
        val next =
            view.followingContext(cursor, word, 400, 300, 1f, tile, CursorFollowMode.MINIMAL)!!
        assertEquals(-100f, next.x, 0f)
        assertEquals(0f, next.y, 0f)
        assertNull(
            view.followingContext(
                cursor,
                PixelRect(0, 100, 30, 20),
                400,
                300,
                1f,
                tile,
                CursorFollowMode.CENTER,
            ),
        )
        // A word below the view, its columns in view, moves the view down alone, just far enough.
        val below =
            view.followingContext(
                PixelRect(20, 320, 10, 20),
                PixelRect(0, 320, 30, 20),
                400,
                300,
                1f,
                tile,
                CursorFollowMode.MINIMAL,
            )!!
        assertEquals(0f, below.x, 0f)
        assertEquals(40f, below.y, 0f)
        assertEquals(0f, followOffset(10f, 20f, 0f, 30f, 100f, -50f, 50f, true), 0f)
    }

    @Test
    fun reducedContextAlwaysContainsCursorAcrossCapacitiesAndPositions() {
        for (col in 0..19) {
            val c =
                TerminalCursorContext(
                    1,
                    TerminalFollowCell(0, col),
                    (0..19).map { listOf(TerminalFollowCell(0, it)) },
                    col,
                    0 to col,
                )
            for (width in 1..21) {
                val t = c.target(width, 1)
                assertTrue("$col $width $t", t.left <= col && t.left + t.width > col)
                assertTrue(t.width <= width)
                assertEquals(1, t.height)
            }
        }
        val twoRows =
            TerminalCursorContext(
                1,
                TerminalFollowCell(1, 5),
                listOf(listOf(TerminalFollowCell(0, 7)), listOf(TerminalFollowCell(1, 0))),
                2,
                1 to 5,
            )
        assertEquals(PixelRect(0, 1, 6, 1), twoRows.target(6, 2))
        val history =
            TerminalCursorContext(
                1,
                TerminalFollowCell(0, 5),
                listOf(
                    listOf(TerminalFollowCell(-1, 0)),
                    listOf(TerminalFollowCell(0, 0)),
                    listOf(TerminalFollowCell(1, 5)),
                    emptyList(),
                ),
                1,
                0 to 5,
            )
        assertEquals(PixelRect(5, 0, 1, 1), history.target(1, 1))
        val over = TerminalCursorContext(1, TerminalFollowCell(0, 0, 2), emptyList(), 0, 0 to 0)
        assertEquals(PixelRect(0, 0, 2, 1), over.target(1, 1))
    }

    @Test
    fun wordPaddingAndBorderSnapUseOnlySpareCapacity() {
        assertEquals(PixelRect(18, 3, 10, 2), PixelRect(20, 3, 6, 2).withHorizontalContext(30, 80))
        assertEquals(PixelRect(0, 3, 13, 2), PixelRect(5, 3, 6, 2).withHorizontalContext(50, 80))
        assertEquals(PixelRect(4, 3, 10, 2), PixelRect(6, 3, 6, 2).withHorizontalContext(50, 80))
        assertEquals(PixelRect(0, 0, 6, 1), PixelRect(1, 0, 3, 1).withHorizontalContext(20, 80))
        assertEquals(PixelRect(74, 0, 6, 1), PixelRect(76, 0, 4, 1).withHorizontalContext(20, 80))
        assertEquals(PixelRect(18, 0, 8, 1), PixelRect(20, 0, 6, 1).withHorizontalContext(8, 80))
        // With only one spare cell, keep the whole word without snapping.
        assertEquals(PixelRect(2, 0, 30, 1), PixelRect(3, 0, 29, 1).withHorizontalContext(30, 80))
        assertEquals(PixelRect(0, 0, 2, 1), PixelRect(0, 0, 2, 1).withHorizontalContext(1, 80))
        for (width in 1..40) for (left in 0..70) for (size in 1..minOf(width, 80 - left)) {
            val word = PixelRect(left, 3, size, 2)
            val framed = word.withHorizontalContext(width, 80)
            assertTrue(framed.left in 0..left)
            assertTrue(framed.left + framed.width in left + size..80)
            assertTrue(framed.width <= width)
            assertEquals(word.top, framed.top)
            assertEquals(word.height, framed.height)
        }
    }

    @Test
    fun paddedWordRevealsBorderThroughBothClippingLayersAndThenStaysStill() {
        val word = PixelRect(3, 0, 6, 1)
        val target = word.withHorizontalContext(30, 80)
        assertEquals(PixelRect(0, 0, 11, 1), target)
        val cursor = PixelRect(8, 0, 1, 1)
        val area = gridPanArea(80, 5, 10f, 20f, 500, 100)
        val pan = GridPan(2, 0).following(cursor, target, area, CursorFollowMode.CENTER)!!
        assertEquals(GridPan.NONE, pan)
        assertNull(pan.following(cursor, target, area, CursorFollowMode.CENTER))
        // The terminal's left edge is still clipped by the desktop after its grid pan resets.
        val view = DesktopViewport()
        val tile = PixelRect(-50, 0, 500, 100)
        val next =
            view.followingContext(
                PixelRect(30, 0, 10, 20),
                PixelRect(-50, 0, 110, 20),
                300,
                100,
                1f,
                tile,
                CursorFollowMode.CENTER,
            )!!
        assertEquals(-50f, next.x, 0f)
        assertNull(
            next.followingContext(
                PixelRect(80, 0, 10, 20),
                PixelRect(0, 0, 110, 20),
                300,
                100,
                1f,
                PixelRect(0, 0, 500, 100),
                CursorFollowMode.CENTER,
            ),
        )
    }

    @Test
    fun constrainedProjectionPrioritizesWholeCursorAndPreservesZoom() {
        assertEquals(10f, followOffset(10f, 30f, 10f, 30f, 5f, 0f, 10f, false), 0f)
        assertEquals(20f, followOffset(110f, 120f, 100f, 120f, 100f, -30f, -20f, false), 0f)
        assertEquals(-20f, followOffset(-20f, -10f, -20f, 10f, 100f, 10f, 20f, false), 0f)
        assertEquals(-65f, followOffset(-20f, -10f, -30f, -10f, 100f, -100f, 100f, true), 0f)
        assertEquals(0f, followOffset(50f, 60f, -10f, 110f, 100f, -100f, 100f, true), 0f)
        val tall =
            TerminalCursorContext(
                1,
                TerminalFollowCell(1, 0),
                listOf(listOf(TerminalFollowCell(0, 0))),
                0,
                1 to 0,
            )
        assertEquals(PixelRect(0, 1, 1, 1), tall.target(5, 1))
        val wrapped =
            TerminalCursorContext(
                1,
                TerminalFollowCell(1, 0),
                listOf(
                    listOf(TerminalFollowCell(0, 0)),
                    listOf(TerminalFollowCell(1, 0)),
                    listOf(TerminalFollowCell(1, 8)),
                ),
                1,
                1 to 0,
            )
        assertEquals(PixelRect(0, 1, 1, 1), wrapped.target(4, 1))
        assertEquals(0f, followOffset(50f, 60f, -10f, 110f, 100f, -100f, 100f, false), 0f)
        val view = DesktopViewport(10f, 20f, 2f)
        assertNull(
            view.followingContext(
                PixelRect(0, 0, 1, 1),
                PixelRect(0, 0, 1, 1),
                0,
                100,
                2f,
                PixelRect(0, 0, 200, 200),
                CursorFollowMode.MINIMAL,
            ),
        )
        assertNull(
            view.followingContext(
                PixelRect(0, 0, 1, 1),
                PixelRect(0, 0, 1, 1),
                100,
                0,
                2f,
                PixelRect(0, 0, 200, 200),
                CursorFollowMode.MINIMAL,
            ),
        )
        val moved =
            view.followingContext(
                PixelRect(120, 120, 10, 10),
                PixelRect(110, 110, 20, 20),
                100,
                100,
                2f,
                PixelRect(0, 0, 300, 300),
                CursorFollowMode.CENTER,
            )!!
        assertEquals(2f, moved.zoom, 0f)
        assertEquals(27.5f, moved.y, 0f)
    }
}
