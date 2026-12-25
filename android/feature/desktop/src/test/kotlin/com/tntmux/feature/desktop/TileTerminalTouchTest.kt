package com.tntmux.feature.desktop

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * One touch on the focused tile's terminal (docs/behavior/desktop-gestures.md, "Selection,
 * scrolling, and links"): two fingers scroll a pane's history or pinch the window's grid, and one
 * finger scrolls history, selects, or is the program's mouse.
 */
class TileTerminalTouchTest {
    // Two panes of 10 by 20 px cells: 7 at the left (40 columns, 10 rows), 8 to its right; 7's
    // program tracks the mouse.
    private val left = TilePane(7u, 0f, 0f, 10f, 20f, 40, 10, mouse = true)
    private val right = TilePane(8u, 400f, 0f, 10f, 20f, 40, 10, mouse = false)

    private fun touch() = TileTerminalTouch(listOf(left, right), slop = 8f, holdMillis = 500)

    private fun f(id: Long, x: Float, y: Float) = DesktopPointer(id, x, y)

    @Test
    fun oneFingerScrollsItsPanesHistoryPastTheGraceAndSlopAndFlingsOnRelease() {
        val t = touch()
        assertEquals(
            "a touch stops a fling",
            TileTouchStep(stop = true),
            t.observe(listOf(f(1, 500f, 50f)), 0),
        )
        // Within the grace a move is nothing yet, however far.
        assertEquals(TileTouchStep(), t.observe(listOf(f(1, 500f, 80f)), 40))
        // Past it and the slop: scrolling, from here (the slop's movement isn't scrolled).
        assertEquals(TileTouchStep(), t.observe(listOf(f(1, 500f, 90f)), 50))
        assertEquals(TileTouchStep(scroll = 8uL to 15f), t.observe(listOf(f(1, 500f, 105f)), 60))
        assertEquals(TileTouchStep(scroll = 8uL to -5f), t.observe(listOf(f(1, 500f, 100f)), 70))
        assertEquals("a held finger keeps scrolling", TileTouchStep(), t.hold(500))
        assertEquals(TileTouchStep(fling = 8uL), t.observe(emptyList(), 80))
        assertEquals("then nothing", TileTouchStep(), t.drain())
    }

    @Test
    fun overItsSelectionAHoldSelectsNothingAndNearAnEdgeAFingerReachesItsOutermostCells() {
        // A selection shows on pane 8: a hold there starts none, its lift is a tap (which clears
        // it), and it can still scroll.
        val over =
            TileTerminalTouch(listOf(left, right), slop = 8f, holdMillis = 500, selectedPane = 8u)
        over.observe(listOf(f(1, 500f, 50f)), 0)
        assertEquals(TileTouchStep(), over.hold(500))
        assertEquals(
            TileTouchStep(tap = 8uL, at = TileCell(8u, 10, 2)),
            over.observe(emptyList(), 600),
        )
        val scrolls =
            TileTerminalTouch(listOf(left, right), slop = 8f, holdMillis = 500, selectedPane = 8u)
        scrolls.observe(listOf(f(1, 500f, 50f)), 0)
        scrolls.hold(500)
        scrolls.observe(listOf(f(1, 500f, 80f)), 600)
        assertEquals(
            TileTouchStep(scroll = 8uL to 10f),
            scrolls.observe(listOf(f(1, 500f, 90f)), 610),
        )
        // Elsewhere (pane 7 is the program's mouse; a pane with none) a hold still selects.
        val other = TileTerminalTouch(listOf(right), slop = 8f, holdMillis = 500, selectedPane = 9u)
        other.observe(listOf(f(1, 500f, 50f)), 0)
        assertEquals(
            TileTouchStep(
                select = TileSelectStep.Start(8u, 10, 2, word = false, x = 100f, y = 50f),
            ),
            other.hold(500),
        )
        // A finger reaching for pane 8's outermost cells (400 by 200 px, 48 px edge inset):
        // 40 px from the left edge selects the first column, and 190 px selects the last row.
        val reach = TileTerminalTouch(listOf(right), slop = 8f, holdMillis = 500, inset = 48f)
        reach.observe(listOf(f(1, 600f, 100f)), 0)
        reach.hold(500)
        assertEquals(
            TileTouchStep(select = TileSelectStep.Extend(8u, 0, 9, 40f, 190f)),
            reach.observe(listOf(f(1, 440f, 190f)), 600),
        )
        // Starting on the left side (never crossing the viewport middle) still reaches column 0
        // smoothly within the edge inset.
        val leftSide = TileTerminalTouch(listOf(right), slop = 8f, holdMillis = 500, inset = 48f)
        leftSide.observe(listOf(f(1, 500f, 100f)), 0)
        assertEquals(
            TileTouchStep(
                select = TileSelectStep.Start(8u, 10, 5, word = false, x = 100f, y = 100f),
            ),
            leftSide.hold(500),
        )
        assertEquals(
            TileTouchStep(select = TileSelectStep.Extend(8u, 0, 5, 40f, 100f)),
            leftSide.observe(listOf(f(1, 440f, 100f)), 600),
        )
    }

    @Test
    fun aTapFocusesItsPaneAndAHeldOneSelects() {
        val tap = touch()
        tap.observe(listOf(f(1, 500f, 50f)), 0)
        assertEquals("within the slop", TileTouchStep(), tap.observe(listOf(f(1, 505f, 53f)), 100))
        // (Where its finger came down: a link there takes it.)
        assertEquals(
            TileTouchStep(tap = 8uL, at = TileCell(8u, 10, 2)),
            tap.observe(emptyList(), 120),
        )
        // A held finger selects from the character it is on (pane 8's column 10, row 2), extends
        // the selection as it moves,
        // within its pane, and finishes it as it lifts; it neither scrolls nor taps.
        val held = touch()
        held.observe(listOf(f(1, 500f, 50f)), 0)
        assertEquals("not yet", TileTouchStep(), held.hold(499))
        assertEquals(
            TileTouchStep(
                select = TileSelectStep.Start(8u, 10, 2, word = false, x = 100f, y = 50f),
            ),
            held.hold(500),
        )
        assertEquals("once", TileTouchStep(), held.hold(600))
        assertEquals(
            TileTouchStep(select = TileSelectStep.Extend(8u, 10, 7, 100f, 150f)),
            held.observe(listOf(f(1, 500f, 150f)), 600),
        )
        assertEquals(
            TileTouchStep(select = TileSelectStep.Extend(8u, 39, 9, 500f, 900f)),
            held.observe(listOf(f(1, 900f, 900f)), 610),
        )
        assertEquals(
            "other fingers wait",
            TileTouchStep(select = TileSelectStep.Extend(8u, 39, 9, 500f, 900f)),
            held.observe(listOf(f(1, 900f, 900f), f(2, 100f, 100f)), 620),
        )
        // A move within the grace decides nothing, so a hold still selects, where the finger now
        // is.
        val early = touch()
        early.observe(listOf(f(1, 500f, 50f)), 0)
        early.observe(listOf(f(1, 500f, 90f)), 30)
        assertEquals(
            TileTouchStep(
                select = TileSelectStep.Start(8u, 10, 4, word = false, x = 100f, y = 90f),
            ),
            early.hold(500),
        )
        assertEquals(
            TileTouchStep(select = TileSelectStep.Extend(8u, 10, 7, 100f, 150f)),
            early.observe(listOf(f(1, 500f, 150f)), 600),
        )
        assertEquals(TileTouchStep(select = TileSelectStep.End), early.observe(emptyList(), 700))
        assertEquals(TileTouchStep(select = TileSelectStep.End), held.observe(emptyList(), 700))
        // The desktop taking a selecting touch finishes it, once.
        val taken = touch()
        taken.observe(listOf(f(1, 500f, 50f)), 0)
        taken.hold(500)
        assertEquals(TileTouchStep(select = TileSelectStep.End), taken.drain())
        assertEquals(TileTouchStep(), taken.drain())
        // A double tap's second selects at once (no grace, no hold) and extends.
        val second =
            TileTerminalTouch(listOf(left, right), slop = 8f, holdMillis = 500, doubleTap = true)
        assertEquals(
            TileTouchStep(
                stop = true,
                select = TileSelectStep.Start(8u, 5, 1, word = true, x = 50f, y = 30f),
            ),
            second.observe(listOf(f(1, 450f, 30f)), 0),
        )
        assertEquals(
            TileTouchStep(select = TileSelectStep.Extend(8u, 15, 1, 150f, 30f)),
            second.observe(listOf(f(1, 550f, 30f)), 10),
        )
        assertEquals(TileTouchStep(), second.hold(500))
        assertEquals(TileTouchStep(select = TileSelectStep.End), second.observe(emptyList(), 600))
        // On the program's pane it is the mouse's, as every touch there: a second click.
        val clicks =
            TileTerminalTouch(listOf(left, right), slop = 8f, holdMillis = 500, doubleTap = true)
        assertEquals(
            TileTouchStep(stop = true, mouse = TileMouseStep.Start(7u, 5, 1)),
            clicks.observe(listOf(f(1, 50f, 30f)), 0),
        )
        assertEquals(
            TileTouchStep(mouse = TileMouseStep.Click, at = TileCell(7u, 5, 1)),
            clicks.observe(emptyList(), 100),
        )
        // A double tap off every pane is nothing.
        assertEquals(
            TileTouchStep(stop = true),
            TileTerminalTouch(listOf(right), slop = 8f, holdMillis = 500, doubleTap = true)
                .observe(listOf(f(1, 50f, 30f)), 0),
        )
        // Off every pane (a letterbox), nothing: below, to the right, above.
        for ((x, y) in listOf(900f to 50f, 500f to -5f, -5f to 50f)) {
            val beyond = touch()
            beyond.observe(listOf(f(1, x, y)), 0)
            assertEquals(TileTouchStep(), beyond.hold(500))
            assertEquals(TileTouchStep(), beyond.observe(emptyList(), 600))
        }
        assertEquals("no finger, no touch", TileTouchStep(), touch().observe(emptyList(), 0))
        assertEquals("nor a hold", TileTouchStep(), touch().hold(500))
        val off = touch()
        off.observe(listOf(f(1, 500f, 300f)), 0)
        assertEquals(TileTouchStep(), off.observe(listOf(f(1, 500f, 360f)), 100))
        assertEquals(TileTouchStep(), off.observe(listOf(f(1, 500f, 380f)), 110))
        assertEquals(TileTouchStep(), off.observe(emptyList(), 120))
        assertEquals(TileTouchStep(), off.hold(500))
    }

    @Test
    fun theApplicationsMouseClicksWheelsDragsAndHolds() {
        val click = touch()
        assertEquals(
            TileTouchStep(stop = true, mouse = TileMouseStep.Start(7u, 10, 2)),
            click.observe(listOf(f(1, 105f, 45f)), 0),
        )
        assertEquals(TileTouchStep(), click.observe(listOf(f(1, 107f, 45f)), 100))
        assertEquals(
            TileTouchStep(mouse = TileMouseStep.Click, at = TileCell(7u, 10, 2)),
            click.observe(emptyList(), 120),
        )
        // A vertical drag past the slop turns the wheel by its whole travel, then by each move.
        val wheel = touch()
        wheel.observe(listOf(f(1, 105f, 45f)), 0)
        assertEquals("the grace", TileTouchStep(), wheel.observe(listOf(f(1, 105f, 75f)), 30))
        assertEquals(
            TileTouchStep(mouse = TileMouseStep.Wheel(40f)),
            wheel.observe(listOf(f(1, 105f, 85f)), 50),
        )
        assertEquals(
            TileTouchStep(mouse = TileMouseStep.Wheel(10f)),
            wheel.observe(listOf(f(1, 105f, 95f)), 60),
        )
        assertEquals(
            "no click after a wheel",
            TileTouchStep(mouse = TileMouseStep.Cancel),
            wheel.observe(emptyList(), 70),
        )
        // Any other drag drags, cell by cell.
        val drag = touch()
        drag.observe(listOf(f(1, 105f, 45f)), 0)
        assertEquals(
            TileTouchStep(mouse = TileMouseStep.Drag(13, 2)),
            drag.observe(listOf(f(1, 135f, 45f)), 50),
        )
        assertEquals(
            TileTouchStep(mouse = TileMouseStep.Drag(15, 3)),
            drag.observe(listOf(f(1, 155f, 65f)), 60),
        )
        assertEquals(TileTouchStep(mouse = TileMouseStep.Cancel), drag.observe(emptyList(), 70))
        // A held finger presses where it is and drags, marking hold state and pane-relative coords
        // for haptic feedback and the magnifier loupe.
        val hold = touch()
        hold.observe(listOf(f(1, 105f, 45f)), 0)
        hold.observe(listOf(f(1, 106f, 46f)), 100)
        assertEquals(
            TileTouchStep(
                mouse = TileMouseStep.Drag(10, 2, held = true, started = true, x = 106f, y = 46f),
            ),
            hold.hold(500),
        )
        assertEquals("once", TileTouchStep(), hold.hold(600))
        assertEquals(
            TileTouchStep(
                mouse = TileMouseStep.Drag(10, 4, held = true, started = false, x = 106f, y = 86f),
            ),
            hold.observe(listOf(f(1, 106f, 86f)), 700),
        )
        // The desktop taking it lets the mouse go.
        assertEquals(TileTouchStep(mouse = TileMouseStep.Cancel), hold.drain())
        assertEquals(TileTouchStep(), hold.drain())
        assertEquals("drained, no hold", TileTouchStep(), hold.hold(900))
        // No hold once it drags, or once a second finger took it.
        val dragged = touch()
        dragged.observe(listOf(f(1, 105f, 45f)), 0)
        dragged.observe(listOf(f(1, 135f, 45f)), 50)
        assertEquals(TileTouchStep(), dragged.hold(500))
        val two = touch()
        two.observe(listOf(f(1, 105f, 45f)), 0)
        two.observe(listOf(f(1, 105f, 45f), f(2, 205f, 45f)), 10)
        assertEquals(TileTouchStep(), two.hold(500))
        // The first finger gone, another still down: the mouse lets go without a click.
        val swapped = touch()
        swapped.observe(listOf(f(1, 105f, 45f)), 0)
        assertEquals(
            TileTouchStep(mouse = TileMouseStep.Cancel),
            swapped.observe(listOf(f(2, 205f, 45f)), 10),
        )
        // A cancelled touch too.
        val cancelled = touch()
        cancelled.observe(listOf(f(1, 105f, 45f)), 0)
        assertEquals(
            TileTouchStep(mouse = TileMouseStep.Cancel),
            cancelled.observe(emptyList(), 50, cancelled = true),
        )
        // A non-held horizontal mouse drag stays unaffected by edge reach (no held flag or ramp).
        val plainDrag = TileTerminalTouch(listOf(left), slop = 8f, holdMillis = 500, inset = 48f)
        plainDrag.observe(listOf(f(1, 105f, 45f)), 0)
        assertEquals(
            TileTouchStep(mouse = TileMouseStep.Drag(4, 2, held = false, started = false)),
            plainDrag.observe(listOf(f(1, 40f, 45f)), 50),
        )
        // A held finger on a mouse-tracking pane uses edge reach so dragging near the left edge
        // reaches column 0 without crossing the viewport middle.
        val edgeMouse = TileTerminalTouch(listOf(left), slop = 8f, holdMillis = 500, inset = 48f)
        edgeMouse.observe(listOf(f(1, 105f, 45f)), 0)
        val heldStart = edgeMouse.hold(500).mouse as TileMouseStep.Drag
        assertEquals(10, heldStart.column)
        assertEquals(2, heldStart.row)
        val heldEdge = edgeMouse.observe(listOf(f(1, 40f, 45f)), 600).mouse as TileMouseStep.Drag
        assertEquals(0, heldEdge.column)
        assertEquals(2, heldEdge.row)
    }

    @Test
    fun inFullscreenTwoFingersSwipeTheStripAndALiftSettlesIt() {
        fun swiping() =
            TileTerminalTouch(listOf(left, right), slop = 8f, holdMillis = 500, swipes = true)
        // Horizontal past the slop: the claim's travel, then each event's average move; a lift
        // settles it (the caller's speed).
        val swipe = swiping()
        swipe.observe(listOf(f(1, 450f, 50f)), 0)
        swipe.observe(listOf(f(1, 450f, 50f), f(2, 550f, 50f)), 10)
        assertEquals(
            TileTouchStep(swipe = -30f to 0),
            swipe.observe(listOf(f(1, 420f, 52f), f(2, 520f, 52f)), 20),
        )
        assertEquals(
            TileTouchStep(swipe = -55f to 1),
            swipe.observe(listOf(f(1, 400f, 52f), f(2, 490f, 52f)), 30),
        )
        assertEquals(TileTouchStep(swipe = 0f to 2), swipe.observe(listOf(f(1, 400f, 52f)), 40))
        assertEquals(TileTouchStep(), swipe.observe(emptyList(), 50))
        // A third finger, or the desktop taking it, cancels it.
        val third = swiping()
        third.observe(listOf(f(1, 450f, 50f)), 0)
        third.observe(listOf(f(1, 450f, 50f), f(2, 550f, 50f)), 10)
        third.observe(listOf(f(1, 420f, 50f), f(2, 520f, 50f)), 20)
        assertEquals(
            TileTouchStep(swipe = 0f to 3),
            third.observe(listOf(f(1, 420f, 50f), f(2, 520f, 50f), f(3, 300f, 90f)), 30),
        )
        val taken = swiping()
        taken.observe(listOf(f(1, 450f, 50f)), 0)
        taken.observe(listOf(f(1, 450f, 50f), f(2, 550f, 50f)), 10)
        taken.observe(listOf(f(1, 420f, 50f), f(2, 520f, 50f)), 20)
        assertEquals(TileTouchStep(swipe = 0f to 3), taken.drain())
        // Vertical motion still scrolls a pane's history; outside fullscreen, horizontal motion
        // swipes nothing.
        val vertical = swiping()
        vertical.observe(listOf(f(1, 450f, 50f)), 0)
        vertical.observe(listOf(f(1, 450f, 50f), f(2, 550f, 50f)), 10)
        assertEquals(
            TileTouchStep(scroll = 8uL to 30f),
            vertical.observe(listOf(f(1, 450f, 80f), f(2, 550f, 80f)), 20),
        )
        val still = touch()
        still.observe(listOf(f(1, 450f, 50f)), 0)
        still.observe(listOf(f(1, 450f, 50f), f(2, 550f, 50f)), 10)
        assertEquals(TileTouchStep(), still.observe(listOf(f(1, 420f, 52f), f(2, 520f, 52f)), 20))
    }

    @Test
    fun twoFingersScrollAPanesHistoryOrPinchTheGridAndEndOneFingersGesture() {
        // Down together on pane 8, then down 30 px: its history.
        val scroll = touch()
        scroll.observe(listOf(f(1, 450f, 50f)), 0)
        assertEquals(
            "two fingers take the touch and stop a fling",
            TileTouchStep(stop = true),
            scroll.observe(listOf(f(1, 450f, 50f), f(2, 550f, 50f)), 10),
        )
        assertEquals(
            TileTouchStep(scroll = 8uL to 30f),
            scroll.observe(listOf(f(1, 450f, 80f), f(2, 550f, 80f)), 20),
        )
        assertEquals(
            TileTouchStep(scroll = 8uL to 10f),
            scroll.observe(listOf(f(1, 450f, 90f), f(2, 550f, 90f)), 30),
        )
        assertEquals(
            "a lift ends it, with no fling",
            TileTouchStep(),
            scroll.observe(listOf(f(2, 550f, 90f)), 40),
        )
        assertEquals(TileTouchStep(), scroll.observe(emptyList(), 50))
        // A second finger ends one finger's scroll (no fling) and the program's mouse.
        val joined = touch()
        joined.observe(listOf(f(1, 105f, 45f)), 0)
        joined.observe(listOf(f(1, 105f, 85f)), 50)
        assertEquals(
            TileTouchStep(mouse = TileMouseStep.Cancel, stop = true),
            joined.observe(listOf(f(1, 105f, 85f), f(2, 205f, 85f)), 60),
        )
        // Across two panes no history scrolls; spreading pinches: start, then each scale, committed
        // on a lift.
        val pinch = touch()
        pinch.observe(listOf(f(1, 300f, 50f)), 0)
        pinch.observe(listOf(f(1, 300f, 50f), f(2, 500f, 50f)), 10)
        assertEquals(
            TileTouchStep(pinch = listOf(1f to 0, 1.2f to 1)),
            pinch.observe(listOf(f(1, 280f, 50f), f(2, 520f, 50f)), 20),
        )
        assertEquals(
            TileTouchStep(pinch = listOf(1.4f to 1)),
            pinch.observe(listOf(f(1, 260f, 50f), f(2, 540f, 50f)), 30),
        )
        assertEquals(
            TileTouchStep(pinch = listOf(1.4f to 2)),
            pinch.observe(listOf(f(1, 260f, 50f)), 40),
        )
        // A third finger, or the desktop taking it, cancels a pinch.
        val third = touch()
        third.observe(listOf(f(1, 300f, 50f)), 0)
        third.observe(listOf(f(1, 300f, 50f), f(2, 500f, 50f)), 10)
        third.observe(listOf(f(1, 280f, 50f), f(2, 520f, 50f)), 20)
        assertEquals(
            TileTouchStep(pinch = listOf(1f to 3)),
            third.observe(listOf(f(1, 280f, 50f), f(2, 520f, 50f), f(3, 400f, 90f)), 30),
        )
        assertEquals(
            "then nothing",
            TileTouchStep(),
            third.observe(listOf(f(1, 280f, 50f), f(2, 520f, 50f)), 40),
        )
        val taken = touch()
        taken.observe(listOf(f(1, 300f, 50f)), 0)
        taken.observe(listOf(f(1, 300f, 50f), f(2, 500f, 50f)), 10)
        taken.observe(listOf(f(1, 280f, 50f), f(2, 520f, 50f)), 20)
        assertEquals(TileTouchStep(pinch = listOf(1f to 3)), taken.drain())
        // Pending two-finger motion is nothing; a lift then drains it with nothing to commit. (Its
        // first finger came down on the program's mouse, which lets go.)
        val pending = touch()
        pending.observe(listOf(f(1, 300f, 50f)), 0)
        assertEquals(
            TileTouchStep(mouse = TileMouseStep.Cancel, stop = true),
            pending.observe(listOf(f(1, 300f, 50f), f(2, 500f, 50f)), 10),
        )
        assertEquals(TileTouchStep(), pending.observe(listOf(f(1, 302f, 51f), f(2, 502f, 51f)), 20))
        assertEquals(TileTouchStep(), pending.observe(listOf(f(1, 302f, 51f)), 30))
        // A second finger off every pane: across, so nothing scrolls; pinching still works.
        val outside = touch()
        outside.observe(listOf(f(1, 450f, 50f)), 0)
        outside.observe(listOf(f(1, 450f, 50f), f(2, 900f, 50f)), 10)
        assertEquals(TileTouchStep(), outside.observe(listOf(f(1, 450f, 80f), f(2, 900f, 80f)), 20))
        // The first finger's pane is the one it came down on, though it drifted off before the
        // second came.
        val drifted = touch()
        drifted.observe(listOf(f(1, 450f, 50f)), 0)
        drifted.observe(listOf(f(1, 390f, 50f)), 20)
        drifted.observe(listOf(f(1, 390f, 50f), f(2, 550f, 50f)), 30)
        assertEquals(
            TileTouchStep(scroll = 8uL to 30f),
            drifted.observe(listOf(f(1, 390f, 80f), f(2, 550f, 80f)), 40),
        )
        // A first finger gone before a second comes: no gesture, no pane of its own.
        val swapped = touch()
        swapped.observe(listOf(f(1, 450f, 50f)), 0)
        assertEquals(TileTouchStep(), swapped.observe(listOf(f(2, 550f, 50f)), 10))
        assertEquals(TileTouchStep(), swapped.observe(listOf(f(2, 550f, 50f), f(3, 560f, 60f)), 20))
    }

    @Test
    fun zeroGridOrCellSizeDoesNotCrashTilePane() {
        val zeroGrid = TilePane(1uL, 0f, 0f, 10f, 20f, columns = 0, rows = 0, mouse = false)
        assertEquals(0, zeroGrid.column(25f))
        assertEquals(0, zeroGrid.row(40f))
        val zeroCell = TilePane(1uL, 0f, 0f, 0f, 0f, columns = 80, rows = 24, mouse = false)
        assertEquals(0, zeroCell.column(25f))
        assertEquals(0, zeroCell.row(40f))

        // Replaced pointers before two-finger capture or mid-swipe drain/fallback safely.
        val missingLead = touch()
        missingLead.observe(listOf(f(1, 450f, 50f)), 0)
        assertEquals(
            TileTouchStep(),
            missingLead.observe(listOf(f(2, 460f, 50f), f(3, 560f, 50f)), 10),
        )
        val duplicateLead = touch()
        duplicateLead.observe(listOf(f(1, 450f, 50f)), 0)
        assertEquals(
            TileTouchStep(),
            duplicateLead.observe(listOf(f(1, 450f, 50f), f(1, 460f, 50f)), 10),
        )
    }
}
