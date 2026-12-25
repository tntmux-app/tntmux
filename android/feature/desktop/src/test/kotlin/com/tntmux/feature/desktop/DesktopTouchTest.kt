package com.tntmux.feature.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One touch on the desktop (docs/behavior/desktop-gestures.md, "Focus and gestures"), decided from
 * its fingers.
 */
class DesktopTouchTest {
    // Two tiles at zoom 1, a focused: their title bars 32 px high, each bar's first 100 px its chip
    // and last 48 px its
    // Fullscreen button, and the focused one's bottom-right 48 px its grip.
    private val rects = listOf("a" to PixelRect(0, 0, 180, 240), "b" to PixelRect(220, 0, 180, 240))
    // What a finger is on follows the focus of the touch made last, as DesktopView judges both from
    // the saved focus.
    private var focus: String? = "a"
    private val hit: (DesktopPointer) -> DesktopHit = { p ->
        val target = desktopTarget(rects, p.x, p.y, 32f, 48f, focus)
        val rect = rects.lastOrNull { it.first == target.tileId }?.second
        val title = target.chrome == DesktopChrome.TITLE && rect != null
        DesktopHit(
            target,
            title && p.x >= rect!!.left + rect.width - 48,
            title && p.x < rect!!.left + 100,
        )
    }

    private fun f(id: Long, x: Float, y: Float) = DesktopPointer(id, x, y)

    /** An event with [held] still down and, when given, [lifting] going up. */
    private fun DesktopTouch.event(vararg held: DesktopPointer, lifting: DesktopPointer? = null) =
        observe(held.toList(), held.toList() + listOfNotNull(lifting), hit)

    private fun touch(focused: String = "a") =
        DesktopTouch(focused, slop = 8f).also { focus = focused }

    // Tile a's grid clipped at its right and bottom: a finger on either edge's mark is that mark's.
    private val marks =
        listOf(
            PixelRect(150, 120, 30, 30) to ClipEdge.RIGHT,
            PixelRect(75, 210, 30, 30) to ClipEdge.BOTTOM,
        )
    private val marked: (DesktopPointer) -> DesktopHit = { p ->
        marks
            .lastOrNull { it.first.contains(p.x, p.y) }
            ?.let { DesktopHit(DesktopTarget("a", DesktopChrome.PAN), edge = it.second) } ?: hit(p)
    }

    private fun DesktopTouch.on(vararg held: DesktopPointer, lifting: DesktopPointer? = null) =
        observe(held.toList(), held.toList() + listOfNotNull(lifting), marked)

    @Test
    fun fingersHeldThroughBothEventsPanByTheirCentroidAndZoomByTheirSpread() {
        val one = desktopPointerMove(listOf(f(1, 10f, 10f)), listOf(f(1, 20f, 15f)))!!
        assertEquals(DesktopPointerMove(10f, 5f, 20f, 15f, 1f), one)
        // Spread about a still centroid: no pan, the span's ratio.
        val spread =
            desktopPointerMove(
                listOf(f(1, 100f, 100f), f(2, 200f, 100f)),
                listOf(f(1, 90f, 100f), f(2, 210f, 100f)),
            )!!
        assertEquals(DesktopPointerMove(0f, 0f, 150f, 100f, 1.2f), spread)
        // Only fingers held through both events count: a new finger moves nothing.
        assertEquals(
            DesktopPointerMove(0f, 0f, 10f, 10f, 1f),
            desktopPointerMove(listOf(f(1, 10f, 10f)), listOf(f(1, 10f, 10f), f(2, 300f, 300f))),
        )
        assertNull(desktopPointerMove(listOf(f(1, 10f, 10f)), listOf(f(2, 10f, 10f))))
        assertEquals("one finger has no span to scale", 1f, one.zoom, 0f)
    }

    @Test
    fun aTapFocusesAnotherTileAndATapOnTheDesktopClearsFocus() {
        val other = touch()
        assertEquals(DesktopGestureMode.FOCUS_ONLY, other.event(f(0, 300f, 100f)).decision.mode)
        val up = other.event(lifting = f(0, 302f, 101f))
        assertTrue(up.ended && up.completed)
        assertEquals("b", up.decision.focusTile)
        assertFalse(other.capturing || up.clearsFocus)
        assertNull(up.button)
        val desktop = touch()
        desktop.event(f(0, 200f, 300f))
        val cleared = desktop.event(lifting = f(0, 200f, 300f))
        assertTrue(cleared.clearsFocus)
        assertNull(cleared.decision.focusTile)
        val own = touch()
        own.event(f(0, 100f, 100f))
        assertNull(
            "the focused tile's own tap is its terminal's",
            own.event(lifting = f(0, 100f, 100f)).decision.focusTile,
        )
    }

    @Test
    fun aMovingFingerPansFromWhereItCrossesTheSlopAndThreeFingersCaptureAnywhere() {
        val pan = touch()
        pan.event(f(0, 200f, 300f))
        assertNull("within the slop nothing moves", pan.event(f(0, 205f, 300f)).move)
        assertFalse(pan.capturing)
        val crossed = pan.event(f(0, 230f, 300f))
        assertTrue(crossed.decision.captureStarted && pan.capturing)
        assertEquals(
            "the capturing event moves the camera with one finger",
            DesktopPointerMove(25f, 0f, 230f, 300f, 1f),
            crossed.move,
        )
        assertEquals(DesktopPointerMove(10f, 2f, 240f, 302f, 1f), pan.event(f(0, 240f, 302f)).move)
        val end = pan.event(lifting = f(0, 240f, 302f))
        assertTrue(end.completed)
        assertFalse("a pan is no tap", end.clearsFocus)
        assertNull(end.decision.focusTile)
        // Over the focused terminal, two fingers are its own; a third captures, without jumping.
        val three = touch()
        three.event(f(0, 100f, 100f))
        assertEquals(
            DesktopGestureMode.TERMINAL,
            three.event(f(0, 100f, 100f), f(1, 110f, 120f)).decision.mode,
        )
        val captured = three.event(f(0, 100f, 100f), f(1, 110f, 120f), f(2, 120f, 140f))
        assertTrue(captured.decision.captureStarted)
        assertNull("its newest finger would jump the camera", captured.move)
        val pinched = three.event(f(0, 90f, 90f), f(1, 110f, 120f), f(2, 130f, 150f))
        assertTrue(pinched.move!!.zoom > 1f)
        assertEquals(
            "one finger lifted keeps the capture",
            DesktopGestureMode.DESKTOP,
            three.event(f(0, 90f, 90f), f(1, 110f, 120f), lifting = f(2, 130f, 150f)).decision.mode,
        )
    }

    @Test
    fun aTitlesButtonActsOnATapThatComesDownAndGoesUpOnIt() {
        val unfocused = touch()
        assertEquals(
            "acts at once",
            DesktopGestureMode.CHROME,
            unfocused.event(f(0, 390f, 10f)).decision.mode,
        )
        val tapped = unfocused.event(lifting = f(0, 391f, 11f))
        assertEquals("b", tapped.button)
        assertEquals("and focuses its tile", "b", tapped.decision.focusTile)
        val focused = touch()
        assertEquals(DesktopGestureMode.TERMINAL, focused.event(f(0, 170f, 10f)).decision.mode)
        assertEquals("a", focused.event(lifting = f(0, 170f, 10f)).button)
        val dragged = touch()
        dragged.event(f(0, 390f, 10f))
        assertTrue(
            "dragging from an unfocused title moves the camera",
            dragged.event(f(0, 360f, 10f)).decision.captureStarted,
        )
        assertNull(dragged.event(lifting = f(0, 390f, 10f)).button)
        val off = touch()
        off.event(f(0, 353f, 10f))
        assertNull("going up off it, within the slop", off.event(lifting = f(0, 350f, 10f)).button)
        val title = touch()
        title.event(f(0, 380f, 10f))
        assertNull(
            "not the chip",
            touch().also { it.event(f(0, 300f, 10f)) }.event(lifting = f(0, 300f, 10f)).button,
        )
        title.event(f(0, 380f, 10f), f(1, 382f, 12f))
        title.event(f(0, 380f, 10f), lifting = f(1, 382f, 12f))
        assertNull("nor two fingers", title.event(lifting = f(0, 380f, 10f)).button)
    }

    @Test
    fun aTitlesChipOpensItsTilesMenuOnATap() {
        val unfocused = touch()
        assertEquals(
            "acts at once",
            DesktopGestureMode.CHROME,
            unfocused.event(f(0, 250f, 10f)).decision.mode,
        )
        val tapped = unfocused.event(lifting = f(0, 251f, 11f))
        assertEquals("b", tapped.menu)
        assertNull(tapped.button)
        val focused = touch()
        focused.event(f(0, 20f, 10f))
        assertEquals("a", focused.event(lifting = f(0, 20f, 10f)).menu)
        val button = touch()
        button.event(f(0, 170f, 10f))
        assertNull(
            "the Fullscreen button isn't the chip",
            button.event(lifting = f(0, 170f, 10f)).menu,
        )
        val moved = touch()
        moved.event(f(0, 20f, 10f))
        moved.event(f(0, 60f, 10f))
        assertNull("a drag moves the tile instead", moved.event(lifting = f(0, 60f, 10f)).menu)
        val off = touch()
        off.event(f(0, 97f, 10f))
        assertNull("going up off it, within the slop", off.event(lifting = f(0, 102f, 10f)).menu)
        val cancelled = touch()
        cancelled.event(f(0, 20f, 10f))
        assertNull(
            cancelled.observe(emptyList(), listOf(f(0, 20f, 10f)), hit, cancelled = true).menu,
        )
    }

    @Test
    fun aBodyControlActsOnATapEvenOnAnotherTileExceptLiveWhichOnlyFocuses() {
        // Each tile's body has a Retry control from 100 to 140 px down.
        val retry = TileControl(TileAction.RETRY)
        fun controlled(hit: (DesktopPointer) -> DesktopHit): (DesktopPointer) -> DesktopHit = { p ->
            hit(p).let { h ->
                if (h.target.chrome == null && h.target.tileId != null && p.y >= 100f && p.y < 140f)
                    h.copy(control = retry, covering = true)
                else h
            }
        }
        val withControls = controlled(hit)
        fun tap(
            touch: DesktopTouch,
            down: DesktopPointer,
            up: DesktopPointer,
            on: (DesktopPointer) -> DesktopHit = withControls,
        ): DesktopTouchStep {
            touch.observe(listOf(down), listOf(down), on)
            return touch.observe(emptyList(), listOf(up), on)
        }
        assertEquals("a" to retry, tap(touch(), f(0, 50f, 120f), f(0, 51f, 121f)).control)
        // On another tile the first tap acts on its control and focuses it too.
        val other = tap(touch(), f(0, 250f, 120f), f(0, 250f, 120f))
        assertEquals("b" to retry, other.control)
        assertEquals("b", other.decision.focusTile)
        assertEquals(
            "with no tile focused",
            "b" to retry,
            tap(DesktopTouch(null, slop = 8f), f(0, 250f, 120f), f(0, 251f, 120f)).control,
        )
        // A pane's Live sits over its content, where a focusing tap lands: on another tile that tap
        // only focuses.
        val live = TileControl(TileAction.LIVE, 7u)
        val withLive: (DesktopPointer) -> DesktopHit = { p ->
            withControls(p).let { h -> if (h.control != null) h.copy(control = live) else h }
        }
        val liveTap = tap(touch(), f(0, 250f, 120f), f(0, 250f, 120f), withLive)
        assertNull(liveTap.control)
        assertEquals("b", liveTap.decision.focusTile)
        assertEquals("a" to live, tap(touch(), f(0, 50f, 120f), f(0, 50f, 120f), withLive).control)
        assertNull("up off it", tap(touch(), f(0, 50f, 138f), f(0, 50f, 142f)).control)
        // Down on one tile's control and up on its neighbour's, within the slop: neither acts.
        val adjacent = listOf("a" to PixelRect(0, 0, 180, 240), "b" to PixelRect(180, 0, 180, 240))
        val across = controlled { p ->
            DesktopHit(desktopTarget(adjacent, p.x, p.y, 32f, 48f, "a"))
        }
        assertNull(tap(touch(), f(0, 178f, 120f), f(0, 183f, 120f), across).control)
        val moved = touch()
        moved.observe(listOf(f(0, 50f, 120f)), listOf(f(0, 50f, 120f)), withControls)
        moved.observe(listOf(f(0, 50f, 100f)), listOf(f(0, 50f, 100f)), withControls)
        assertNull(moved.observe(emptyList(), listOf(f(0, 50f, 120f)), withControls).control)
        val cancelled = touch("b")
        cancelled.observe(listOf(f(0, 50f, 120f)), listOf(f(0, 50f, 120f)), withControls)
        assertNull(
            cancelled
                .observe(emptyList(), listOf(f(0, 50f, 120f)), withControls, cancelled = true)
                .control,
        )
    }

    @Test
    fun aFingerThatComesDownIsNewEvenWithALiftedFingersPointerId() {
        val fingers = DesktopFingers()
        fingers.down(0)
        fingers.down(1)
        val first = fingers.id(1)
        assertEquals("the same finger keeps its id", first, fingers.id(1))
        fingers.up(1)
        fingers.down(1)
        assertNotEquals(first, fingers.id(1))
        // Two fingers on the focused tile, one lifts, and Android's next down reuses its pointer id
        // on b: a new finger from
        // another tile, so the desktop's.
        val touch = touch()
        val a = DesktopFingers().apply { down(0) }
        touch.event(f(a.id(0), 100f, 100f))
        a.down(1)
        touch.event(f(a.id(0), 100f, 100f), f(a.id(1), 110f, 110f))
        val lifted = a.id(1)
        a.up(1)
        touch.event(f(a.id(0), 100f, 100f), lifting = f(lifted, 110f, 110f))
        a.down(1)
        assertEquals(
            DesktopGestureMode.DESKTOP,
            touch.event(f(a.id(0), 100f, 100f), f(a.id(1), 300f, 100f)).decision.mode,
        )
    }

    @Test
    fun theFocusedTitleOrAGripDragsItsTileFromPastTheSlopUntilTheTouchIsTaken() {
        val move = touch()
        assertNull("down on a's title", move.event(f(0, 100f, 10f)).drag)
        assertNull("within the slop", move.event(f(0, 105f, 10f)).drag)
        val started = move.event(f(0, 120f, 10f)).drag!!
        assertTrue(started.started)
        assertEquals("a", started.tileId)
        assertFalse(started.resize)
        assertEquals("only what lies past the slop", 12f, started.dx, 1e-4f)
        assertEquals(0f, started.dy, 0f)
        assertEquals(120f, started.x, 0f)
        assertEquals(10f, started.y, 0f)
        val next = move.event(f(0, 130f, 14f)).drag!!
        assertEquals(
            DesktopDragStep("a", resize = false, dx = 10f, dy = 4f, x = 130f, y = 14f),
            next,
        )
        val end = move.event(lifting = f(0, 130f, 14f))
        assertEquals(DesktopDragStep("a", resize = false, ended = true), end.drag)
        assertNull("a drag is no tap", end.decision.focusTile)
        // The focused tile's grip resizes it; a second finger takes the touch and cancels the drag.
        val grip = touch("b")
        assertEquals(DesktopGestureMode.GRIP, grip.event(f(0, 390f, 230f)).decision.mode)
        assertTrue(
            grip.event(f(0, 370f, 210f)).drag!!.let { it.started && it.resize && it.tileId == "b" },
        )
        assertEquals(
            DesktopDragStep("b", resize = true, cancelled = true),
            grip.event(f(0, 370f, 210f), f(1, 300f, 100f)).drag,
        )
        assertNull("and it stays over", grip.event(f(0, 360f, 200f), f(1, 300f, 100f)).drag)
        // An unfocused title pans the camera instead; a second finger or a cancel takes a title's
        // drag away.
        val other = touch()
        other.event(f(0, 300f, 10f))
        assertNull(other.event(f(0, 330f, 10f)).drag)
        val two = touch()
        two.event(f(0, 100f, 10f))
        two.event(f(0, 120f, 10f))
        assertEquals(
            DesktopDragStep("a", resize = false, cancelled = true),
            two.event(f(0, 120f, 10f), f(1, 100f, 100f)).drag,
        )
        val cancelled = touch()
        cancelled.event(f(0, 100f, 10f))
        cancelled.event(f(0, 120f, 10f))
        assertEquals(
            DesktopDragStep("a", resize = false, cancelled = true),
            cancelled.observe(emptyList(), listOf(f(0, 120f, 10f)), hit, cancelled = true).drag,
        )
    }

    @Test
    fun aGripsTapIsOneUnmovedFingerDownAndUpOnIt() {
        val tap = touch("b")
        tap.event(f(0, 390f, 230f))
        val up = tap.event(lifting = f(0, 391f, 231f))
        assertEquals("b", up.gripTap)
        assertNull("its tile is already focused", up.decision.focusTile)
        // An unfocused tile has no grip: a tap where it would be only focuses that tile.
        val unfocused = touch()
        assertEquals(DesktopGestureMode.FOCUS_ONLY, unfocused.event(f(0, 390f, 230f)).decision.mode)
        val focusing = unfocused.event(lifting = f(0, 391f, 231f))
        assertNull(focusing.gripTap)
        assertEquals("b", focusing.decision.focusTile)
        val moved = touch("b")
        moved.event(f(0, 390f, 230f))
        moved.event(f(0, 370f, 210f))
        assertNull("a drag is no tap", moved.event(lifting = f(0, 390f, 230f)).gripTap)
        val off = touch("b")
        off.event(f(0, 353f, 193f))
        assertNull("up off the grip", off.event(lifting = f(0, 350f, 193f)).gripTap)
        val two = touch("b")
        two.event(f(0, 390f, 230f))
        two.event(f(0, 390f, 230f), f(1, 380f, 220f))
        two.event(f(0, 390f, 230f), lifting = f(1, 380f, 220f))
        assertNull(two.event(lifting = f(0, 390f, 230f)).gripTap)
        val cancelled = touch("b")
        cancelled.event(f(0, 390f, 230f))
        assertNull(
            cancelled.observe(emptyList(), listOf(f(0, 390f, 230f)), hit, cancelled = true).gripTap,
        )
        assertNull(
            "nor the title",
            touch("b")
                .also { it.event(f(0, 300f, 100f)) }
                .event(lifting = f(0, 300f, 100f))
                .gripTap,
        )
    }

    @Test
    fun aClippedGridsMarkPansItAsAGripResizesAndATapOnItJumps() {
        // The mark takes the first finger as a grip does, on the focused tile; the grid follows
        // from past the slop.
        val drag = touch()
        assertEquals(DesktopGestureMode.GRIP, drag.on(f(0, 165f, 135f)).decision.mode)
        assertNull("within the slop", drag.on(f(0, 160f, 135f)).drag)
        val started = drag.on(f(0, 145f, 135f)).drag!!
        assertTrue(started.started && started.pan && !started.resize)
        assertEquals("a", started.tileId)
        assertEquals(145f, started.x, 0f)
        assertEquals(135f, started.y, 0f)
        assertEquals(
            DesktopDragStep(
                "a",
                resize = false,
                pan = true,
                dx = -5f,
                dy = 3f,
                x = 140f,
                y = 138f,
            ),
            drag.on(f(0, 140f, 138f)).drag,
        )
        val end = drag.on(lifting = f(0, 140f, 138f))
        assertEquals(DesktopDragStep("a", resize = false, pan = true, ended = true), end.drag)
        assertNull("a drag is no tap", end.panTap)
        // A tap on a mark jumps its grid that way; it's no grip's tap.
        val tap = touch()
        tap.on(f(0, 90f, 220f))
        val up = tap.on(lifting = f(0, 91f, 221f))
        assertEquals("a" to ClipEdge.BOTTOM, up.panTap)
        assertNull(up.decision.focusTile)
        assertNull(up.gripTap)
        // Not when it comes up off the mark, and a second finger takes its drag.
        val off = touch()
        off.on(f(0, 151f, 121f))
        assertNull(off.on(lifting = f(0, 148f, 121f)).panTap)
        val two = touch()
        two.on(f(0, 165f, 135f))
        two.on(f(0, 145f, 135f))
        assertEquals(
            DesktopDragStep("a", resize = false, pan = true, cancelled = true),
            two.on(f(0, 145f, 135f), f(1, 100f, 100f)).drag,
        )
        assertNull(two.on(lifting = f(0, 145f, 135f)).panTap)
    }

    @Test
    fun aCancelledOrBlockedTouchActsOnNothing() {
        val cancelled = touch()
        cancelled.event(f(0, 390f, 10f))
        val end = cancelled.observe(emptyList(), listOf(f(0, 390f, 10f)), hit, cancelled = true)
        assertTrue(end.ended)
        assertFalse(end.completed || end.clearsFocus)
        assertNull(end.button)
        val desk = touch()
        desk.event(f(0, 200f, 300f))
        assertFalse(
            desk.observe(emptyList(), listOf(f(0, 200f, 300f)), hit, cancelled = true).clearsFocus,
        )
        // A grip's finger and another: blocked, and the camera stays.
        val across = touch("b")
        across.event(f(0, 390f, 230f))
        val blocked = across.event(f(0, 390f, 230f), f(1, 100f, 100f))
        assertEquals("a grip and another finger", DesktopGestureMode.BLOCKED, blocked.decision.mode)
        assertNull(across.event(f(0, 380f, 220f), f(1, 130f, 100f)).move)
        assertFalse(across.capturing)
        // Fingers from the focused terminal and another tile are the desktop's pan and zoom.
        val zoom = touch()
        zoom.event(f(0, 100f, 100f))
        assertEquals(
            DesktopGestureMode.DESKTOP,
            zoom.event(f(0, 100f, 100f), f(1, 300f, 100f)).decision.mode,
        )
        assertTrue(zoom.capturing)
        assertNotNull(zoom.event(f(0, 90f, 100f), f(1, 330f, 100f)).move)
        // So is a pinch on the focused terminal once handed over: the capture starts with the next
        // event.
        val pinch = touch()
        pinch.event(f(0, 60f, 100f))
        assertEquals(
            DesktopGestureMode.TERMINAL,
            pinch.event(f(0, 60f, 100f), f(1, 100f, 100f)).decision.mode,
        )
        pinch.takeForDesktop()
        val taken = pinch.event(f(0, 50f, 100f), f(1, 110f, 100f))
        assertTrue(taken.decision.captureStarted)
        assertNull("the capture's first event moves nothing", taken.move)
        assertTrue(pinch.event(f(0, 40f, 100f), f(1, 120f, 100f)).move!!.zoom > 1f)
        assertThrows(IllegalStateException::class.java) {
            cancelled.event(f(0, 1f, 1f))
        }
    }

    @Test
    fun oneFingerZoomScaleDoublesDownHalvesUpAndGuardsInvalidInputs() {
        assertEquals(1f, oneFingerZoomScale(0f, 150f), 0f)
        assertEquals(2f, oneFingerZoomScale(150f, 150f), 1e-5f)
        assertEquals(0.5f, oneFingerZoomScale(-150f, 150f), 1e-5f)
        assertEquals(
            "exact round-trip when dragging down then back up",
            1f,
            oneFingerZoomScale(90f, 150f) * oneFingerZoomScale(-90f, 150f),
            1e-5f,
        )
        assertTrue(oneFingerZoomScale(1_000_000f, 150f).isFinite())
        assertTrue(oneFingerZoomScale(-1_000_000f, 150f) > 0f)
        assertEquals(1f, oneFingerZoomScale(Float.NaN, 150f), 0f)
        assertEquals(1f, oneFingerZoomScale(50f, 0f), 0f)
        assertEquals(1f, oneFingerZoomScale(50f, -10f), 0f)
        assertEquals(1f, oneFingerZoomScale(50f, Float.POSITIVE_INFINITY), 0f)
    }

    @Test
    fun armedOneFingerZoomLatchesOnVerticalDragAndTransitionsCleanly() {
        val zoom = OneFingerZoom(focalX = 200f, focalY = 150f, doubleDistance = 150f)

        // Vertical drag down past slop latches immediately, applies only past-slop delta, and
        // scales around the fixed focal point with zero pan.
        val zoomIn =
            DesktopTouch(focused = null, slop = 8f, oneFingerZoom = zoom).also { focus = null }
        assertNull(zoomIn.event(f(0, 50f, 50f)).move)
        assertNull("within slop", zoomIn.event(f(0, 50f, 56f)).move)
        assertFalse(zoomIn.capturing)
        val latched = zoomIn.event(f(0, 50f, 74f))
        assertTrue(latched.decision.captureStarted && zoomIn.capturing)
        assertEquals(
            DesktopPointerMove(0f, 0f, 200f, 150f, oneFingerZoomScale(16f, 150f)),
            latched.move,
        )
        // Horizontal wobble with zero vertical delta emits no move; disarmOneFingerZoom after
        // latching is a no-op; dragging up zooms out.
        zoomIn.disarmOneFingerZoom()
        assertNull(zoomIn.event(f(0, 80f, 74f)).move)
        val zoomedOut = zoomIn.event(f(0, 90f, 24f))
        assertEquals(
            DesktopPointerMove(0f, 0f, 200f, 150f, oneFingerZoomScale(-50f, 150f)),
            zoomedOut.move,
        )
        // Adding a second finger mid-zoom hands off to standard multi-finger pan/pinch without a
        // camera jump on POINTER_DOWN.
        val handoff = zoomIn.event(f(0, 90f, 24f), f(1, 290f, 24f))
        assertNull("no jump on second finger down", handoff.move)
        assertEquals(DesktopGestureMode.DESKTOP, handoff.decision.mode)
        val spread = zoomIn.event(f(0, 70f, 24f), f(1, 310f, 24f))
        assertTrue("subsequent two-finger spread pinches normally", spread.move!!.zoom > 1f)
        val end = zoomIn.event(f(0, 70f, 24f), lifting = f(1, 310f, 24f))
        assertFalse(end.ended)
        assertTrue(zoomIn.event(lifting = f(0, 70f, 24f)).completed)

        // Horizontal drag disarms one-finger zoom and falls through to normal panning.
        val horiz =
            DesktopTouch(focused = null, slop = 8f, oneFingerZoom = zoom).also { focus = null }
        horiz.event(f(0, 200f, 260f))
        val panned = horiz.event(f(0, 230f, 262f))
        assertTrue(panned.decision.captureStarted)
        assertEquals(DesktopPointerMove(30f, 2f, 230f, 262f, 1f), panned.move)

        // Lifting without crossing slop stays a normal tap (clears focus when on empty desktop).
        val tap = DesktopTouch(focused = "a", slop = 8f, oneFingerZoom = zoom).also { focus = "a" }
        tap.event(f(0, 200f, 260f))
        val lifted = tap.event(lifting = f(0, 202f, 261f))
        assertTrue(lifted.tap && lifted.clearsFocus)
        assertFalse(tap.capturing)

        // Vertical drag on focused tile's blank title bar latches zoom and cancels title drag.
        val title =
            DesktopTouch(focused = "a", slop = 8f, oneFingerZoom = zoom).also { focus = "a" }
        title.event(f(0, 110f, 10f))
        val titleZoom = title.event(f(0, 110f, 40f))
        assertTrue(titleZoom.decision.captureStarted && titleZoom.move!!.zoom > 1f)
        assertNull("tile drag never started", titleZoom.drag)

        // Disarming before slop crossing (for example, long-press selection or edge peek)
        // suppresses zoom.
        val disarmed =
            DesktopTouch(focused = "a", slop = 8f, oneFingerZoom = zoom).also { focus = "a" }
        disarmed.event(f(0, 100f, 100f))
        disarmed.disarmOneFingerZoom()
        val afterDisarm = disarmed.event(f(0, 100f, 140f))
        assertEquals(DesktopGestureMode.TERMINAL, afterDisarm.decision.mode)
        assertNull(afterDisarm.move)

        // A second finger before latching disarms zoom; cancellation ends cleanly.
        val twoBefore =
            DesktopTouch(focused = null, slop = 8f, oneFingerZoom = zoom).also { focus = null }
        twoBefore.event(f(0, 200f, 260f))
        val twoDown = twoBefore.event(f(0, 200f, 260f), f(1, 250f, 260f))
        assertTrue(twoDown.decision.captureStarted)
        assertNull(twoDown.move)
        val cancelZoom =
            DesktopTouch(focused = null, slop = 8f, oneFingerZoom = zoom).also { focus = null }
        cancelZoom.event(f(0, 200f, 260f))
        cancelZoom.event(f(0, 200f, 290f))
        val cancelled =
            cancelZoom.observe(emptyList(), listOf(f(0, 200f, 290f)), hit, cancelled = true)
        assertTrue(cancelled.ended && !cancelled.completed)

        // Cancel before latching disarms cleanly, a single-event flick past slop on lift does not
        // latch zoom, and a pointer swap mid-zoom hands off without jumping.
        val cancelBefore =
            DesktopTouch(focused = null, slop = 8f, oneFingerZoom = zoom).also { focus = null }
        cancelBefore.event(f(0, 200f, 260f))
        val cancelledBefore =
            cancelBefore.observe(emptyList(), listOf(f(0, 200f, 260f)), hit, cancelled = true)
        assertTrue(cancelledBefore.ended && !cancelledBefore.completed)
        assertFalse(cancelBefore.capturing)

        val liftFlick =
            DesktopTouch(focused = null, slop = 8f, oneFingerZoom = zoom).also { focus = null }
        liftFlick.event(f(0, 200f, 260f))
        val flicked = liftFlick.event(lifting = f(0, 200f, 290f))
        assertTrue(flicked.ended && !flicked.tap)
        assertNull(flicked.move)

        val swapped =
            DesktopTouch(focused = null, slop = 8f, oneFingerZoom = zoom).also { focus = null }
        swapped.event(f(0, 200f, 260f))
        assertNotNull(swapped.event(f(0, 200f, 290f)).move)
        assertNull("pointer replacement transitions cleanly", swapped.event(f(1, 200f, 300f)).move)

        // Calling takeForDesktop disarms an armed one-finger zoom candidate, and a second pointer
        // lifting in the same event (all.size > 1 while pressed.size == 1) disarms without a false
        // zero-displacement latch.
        val taken =
            DesktopTouch(focused = "a", slop = 8f, oneFingerZoom = zoom).also { focus = "a" }
        taken.event(f(0, 100f, 100f))
        taken.takeForDesktop()
        val afterTake = taken.event(f(0, 100f, 130f))
        assertTrue(afterTake.decision.captureStarted)
        assertEquals(DesktopPointerMove(0f, 30f, 100f, 130f, 1f), afterTake.move)

        val extraLift =
            DesktopTouch(focused = "a", slop = 8f, oneFingerZoom = zoom).also { focus = "a" }
        extraLift.event(f(0, 100f, 100f))
        val simultaneous = extraLift.event(f(0, 100f, 100f), lifting = f(1, 100f, 140f))
        assertEquals(DesktopGestureMode.TERMINAL, simultaneous.decision.mode)
        assertNull(simultaneous.move)
    }
}
