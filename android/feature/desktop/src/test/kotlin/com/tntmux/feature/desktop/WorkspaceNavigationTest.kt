package com.tntmux.feature.desktop

import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.model.raised
import com.tntmux.core.testing.CollectionFixture
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.navigationCollection
import com.tntmux.core.workspace.NavigationKind
import com.tntmux.core.workspace.applyNavigation
import com.tntmux.core.workspace.fullscreenNeighbour
import com.tntmux.core.workspace.fullscreenPresentationSet
import com.tntmux.core.workspace.fullscreenTiles
import com.tntmux.core.workspace.grid
import com.tntmux.core.workspace.navigationRequest
import com.tntmux.core.workspace.stripCommit
import com.tntmux.core.workspace.stripSlot
import com.tntmux.core.workspace.stripTiles
import com.tntmux.core.workspace.windowDestinations
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WorkspaceNavigationTest {
    @Test
    fun windowsAreOrderedByIdNotStackAndNeverCrossIdentityBoundaries() {
        val saved = navigationCollection()
        val a = saved.tiles.first()
        val excluded =
            listOf(
                a.copy(id = "unbound", windowId = null),
                a.copy(id = "other-session", sessionId = 99u),
                a.copy(id = "other-host", hostId = "alias"),
                a.copy(
                    id = "other-settings",
                    hostFingerprint = host().copy(port = host().port + 1).connectionFingerprint(),
                ),
                a.copy(id = "other-identity", identity = a.identity.copy(serverStarted = 999u)),
            )
        assertEquals(
            listOf("a", "b"),
            saved.copy(tiles = saved.tiles.reversed() + excluded).windowDestinations().map {
                it.id
            },
        )
        assertTrue(saved.copy(focusedTileId = null).windowDestinations().isEmpty())
        assertTrue(
            saved.copy(tiles = excluded, focusedTileId = "unbound").windowDestinations().isEmpty(),
        )
        assertEquals("b", saved.raised("a").navigationRequest(NavigationKind.WINDOW, 1)!!.targetId)
    }

    @Test
    fun boundariesDoNotWrapOrInventWindowTargets() {
        val saved = navigationCollection()
        assertNull(saved.navigationRequest(NavigationKind.WINDOW, -1))
        assertNull(saved.raised("b").navigationRequest(NavigationKind.WINDOW, 1))
        assertNull(saved.copy(focusedTileId = null).navigationRequest(NavigationKind.WINDOW, 1))
        assertThrows(IllegalArgumentException::class.java) {
            saved.navigationRequest(NavigationKind.WINDOW, 0)
        }
    }

    @Test
    fun windowSwitchPreservesGeometryGridsCameraAndViewingMode() {
        for (fullscreen in listOf(null, "a")) {
            val saved =
                navigationCollection().let {
                    it.copy(
                        fullscreenTileId = fullscreen,
                        tiles =
                            it.tiles.map { tile ->
                                tile.copy(textSize = TileTextSize(12f, tile.grid!!))
                            },
                    )
                }
            val switched =
                saved.applyNavigation(saved.navigationRequest(NavigationKind.WINDOW, 1)!!)
            assertEquals("b", switched.focusedTileId)
            assertEquals("b", switched.tiles.last().id)
            assertEquals(if (fullscreen == null) null else "b", switched.fullscreenTileId)
            assertEquals(saved.viewport, switched.viewport)
            assertEquals(saved.tiles.toSet(), switched.tiles.toSet())
            val back =
                switched.applyNavigation(switched.navigationRequest(NavigationKind.WINDOW, -1)!!)
            assertEquals("a", back.focusedTileId)
            assertEquals(saved.viewport, back.viewport)
        }
    }

    @Test
    fun staleOriginAndRemovedTargetsNeverRedirect() {
        val saved = navigationCollection()
        val request = saved.navigationRequest(NavigationKind.WINDOW, 1)!!
        for (changed in
            listOf(
                saved.raised("b"),
                saved.copy(tiles = saved.tiles.take(1)),
                saved.copy(tiles = saved.tiles.map { it.copy(windowId = 99u) }),
            )) {
            assertThrows(IllegalStateException::class.java) { changed.applyNavigation(request) }
        }
        assertThrows(IllegalStateException::class.java) {
            saved.applyNavigation(request.copy(targetId = "missing"))
        }
    }

    // The edge drawer is the remaining navigation swipe: hold, then drag right to open or left to
    // close.
    @Test
    fun swipeRequiresDistanceAndDominanceAndMapsDirectionWithoutVelocity() {
        assertTrue(DRAWER_PEEK_MILLIS in 251L..399L)
        assertEquals(640f, drawerWidth(1000f, 2f))
        assertEquals(340f, drawerWidth(400f, 2f))
        assertEquals(1f, drawerWidth(0f, 2f))

        // Before the peek, slop in either axis, another pointer or a terminal veto leaves the touch
        // alone.
        for ((dx, dy) in listOf(11f to 0f, 0f to -11f)) {
            val slop = DrawerGesture(300f, 10f, false)
            assertTrue(slop.move(dx / 2, dy / 2, 1))
            assertFalse(slop.move(dx, dy, 1))
            assertFalse(slop.peek(24f, false))
            assertEquals(0f, slop.reveal)
            assertNull(slop.release(false, false))
        }
        val vetoed = DrawerGesture(300f, 10f, false)
        assertFalse(vetoed.peek(24f, true))
        assertTrue(vetoed.move(0f, 0f, 1))
        assertFalse(vetoed.claimed)
        val twoFingers = DrawerGesture(300f, 10f, false)
        assertFalse(twoFingers.move(0f, 0f, 2))
        assertFalse(twoFingers.peek(24f, false))
        // Slop is straight-line distance, like the terminal and desktop handlers.
        val diagonal = DrawerGesture(300f, 10f, false)
        assertTrue(diagonal.move(7f, 7f, 1))
        assertFalse(diagonal.move(7.1f, 7.1f, 1))
        assertFalse(diagonal.peek(24f, false))
        val undecidedNan = DrawerGesture(300f, 10f, false)
        assertTrue(undecidedNan.move(Float.NaN, Float.NaN, 1))
        assertTrue(undecidedNan.peek(24f, false))

        // A claimed edge touch follows only horizontal motion, clamps, and opens from exactly half.
        val edge = DrawerGesture(300f, 10f, false)
        assertTrue(edge.peek(24f, false))
        assertTrue(edge.claimed)
        assertEquals(24f, edge.reveal)
        assertTrue(edge.peek(99f, false))
        assertEquals(24f, edge.reveal)
        assertTrue(edge.move(500f, 0f, 1))
        assertEquals(300f, edge.reveal)
        assertTrue(edge.move(-100f, 0f, 1))
        assertEquals(0f, edge.reveal)
        assertTrue(edge.move(126f, 400f, 1))
        assertEquals(150f, edge.reveal)
        assertEquals(true, edge.release(false, false))
        edge.move(125.9f, 0f, 1)
        assertEquals(false, edge.release(false, false))
        assertNull(edge.release(true, false))
        edge.move(Float.NaN, 0f, 1)
        assertEquals(false, edge.release(false, false))
        edge.move(Float.POSITIVE_INFINITY, 0f, 1)
        assertEquals(true, edge.release(false, false))
        assertEquals(20f, DrawerGesture(20f, 10f, false).apply { peek(24f, false) }.reveal)
        // Another pointer hands the claimed touch back with nothing committed.
        assertFalse(edge.move(200f, 0f, 3))
        assertFalse(edge.claimed)
        assertEquals(0f, edge.reveal)
        assertNull(edge.release(false, false))

        // An open drawer never peeks; a scrim tap closes, a panel tap does not, and leftward drags
        // close.
        val tap = DrawerGesture(300f, 10f, true)
        assertFalse(tap.peek(24f, false))
        assertEquals(300f, tap.reveal)
        assertTrue(tap.move(5f, 5f, 1))
        assertEquals(false, tap.release(false, true))
        assertNull(tap.release(false, false))
        assertNull(tap.release(true, true))
        val drag = DrawerGesture(300f, 10f, true)
        assertTrue(drag.move(-20f, 15.9f, 1))
        assertTrue(drag.claimed)
        assertEquals(280f, drag.reveal)
        assertTrue(drag.move(40f, 0f, 1))
        assertEquals(300f, drag.reveal)
        drag.move(-150f, 0f, 1)
        assertEquals(true, drag.release(false, true))
        drag.move(-151f, 0f, 1)
        assertEquals(false, drag.release(false, false))
        assertNull(drag.release(true, false))
        val scroll = DrawerGesture(300f, 10f, true)
        assertFalse(scroll.move(-15f, 12f, 1))
        assertFalse(scroll.claimed)
        assertEquals(300f, scroll.reveal)
        assertNull(scroll.release(false, true))
        val pinch = DrawerGesture(300f, 10f, true)
        assertTrue(pinch.move(-30f, 0f, 1))
        assertFalse(pinch.move(-30f, 0f, 2))
        assertEquals(300f, pinch.reveal)
        assertNull(pinch.release(false, true))

        // Fullscreen tile swipes: horizontal-dominant motion past slop claims, then the strip
        // follows the finger.
        assertEquals(64f, swipeThreshold(2f, 10f))
        assertEquals(50f, swipeThreshold(1f, 25f))
        val left = NavigationSwipe(10f)
        assertFalse(left.move(-10f, 0f))
        assertFalse(left.move(-11f, 8.9f))
        assertFalse(left.claimed)
        assertTrue(left.move(-11f, 8.8f))
        assertTrue(left.move(0f, 0f))
        assertTrue(left.claimed)
        assertTrue(left.settles)
        assertFalse("Never claimed", NavigationSwipe(10f).settles)
        val second =
            NavigationSwipe(10f).apply {
                move(80f, 0f)
                additionalPointer()
            }
        assertTrue(second.claimed)
        assertFalse("Another pointer cancels", second.settles)
        assertFalse(NavigationSwipe(10f).apply { additionalPointer() }.move(80f, 0f))

        // Release: half the width commits; a fling past the deliberate distance goes the way it was
        // flung.
        fun settle(
            offset: Float,
            velocity: Float = 0f,
            previous: Boolean = true,
            next: Boolean = true,
        ) = settleDirection(offset, velocity, 400f, 64f, 800f, previous, next)
        assertEquals(1, settle(-200f))
        assertEquals(0, settle(-199.9f))
        assertEquals(-1, settle(200f))
        assertEquals(1, settle(-64f, -800f))
        assertEquals(0, settle(-63.9f, -5000f))
        assertEquals(0, settle(-64f, -799f))
        assertEquals(-1, settle(64f, 800f))
        // Flung back against the drag returns, however far it went.
        assertEquals(0, settle(-390f, 900f))
        assertEquals(0, settle(390f, -900f))
        // A missing neighbour, no motion, or a broken measurement never commits.
        assertEquals(0, settle(-300f, next = false))
        assertEquals(0, settle(300f, previous = false))
        assertEquals(0, settle(0f, -900f))
        for ((offset, velocity) in
            listOf(
                Float.NaN to 0f,
                Float.NEGATIVE_INFINITY to 0f,
                -300f to Float.NaN,
            )) assertEquals(0, settle(offset, velocity))
        assertEquals(400f, TILE_FLING_DP_PER_SECOND)

        // The strip follows 1:1 up to a whole tile, and resists at an end, toward an eighth of the
        // width.
        assertEquals(-150f, stripOffset(-150f, 400f, true, true))
        assertEquals(-400f, stripOffset(-900f, 400f, true, true))
        assertEquals(400f, stripOffset(900f, 400f, true, false))
        assertEquals(-rubberBand(150f, 400f), stripOffset(-150f, 400f, true, false))
        assertEquals(rubberBand(150f, 400f), stripOffset(150f, 400f, false, true))
        assertEquals(0f, stripOffset(Float.NaN, 400f, true, true))
        assertEquals(50f * 10f / 210f, rubberBand(10f, 400f), .001f) // about a quarter at first
        assertEquals(50f * 1000f / 1200f, rubberBand(1000f, 400f), .01f)
        assertTrue(rubberBand(1e9f, 400f) < 50f)
        assertEquals(0f, rubberBand(0f, 400f))
        assertEquals(0f, rubberBand(100f, 0f))
        // A caught strip recovers the drag behind its offset, so the end's resistance is not
        // applied twice.
        for (drag in listOf(10f, 150f, 900f)) {
            assertEquals(
                drag,
                stripDrag(stripOffset(drag, 400f, false, true), 400f, false, true),
                drag / 1000f,
            )
            assertEquals(
                -drag,
                stripDrag(stripOffset(-drag, 400f, true, false), 400f, true, false),
                drag / 1000f,
            )
        }
        assertEquals(-150f, stripDrag(-150f, 400f, true, true))
        assertEquals(150f, stripDrag(150f, 400f, true, true))
        assertEquals(Float.MAX_VALUE, unRubberBand(50f, 400f))
    }

    @Test
    fun fullscreenTileSwipesFollowDesktopPositionNotStackingAndStopAtTheEnds() {
        val base = navigationCollection()
        val a = base.tiles.first()
        fun at(id: String, x: Float, y: Float) =
            a.copy(id = id, bounds = TileRect(x, y, 200f, 200f))
        val saved =
            base.copy(
                tiles =
                    listOf(
                        at("right", 500f, 0f),
                        at("low", 0f, 300f),
                        at("top", 0f, 0f),
                        at("tie", 0f, 0f),
                    ),
                focusedTileId = "top",
                fullscreenTileId = "top",
            )
        assertEquals(listOf("tie", "top", "low", "right"), saved.fullscreenTiles().map { it.id })
        assertTrue(saved.copy(fullscreenTileId = null).fullscreenTiles().isEmpty())
        assertNull(saved.copy(fullscreenTileId = null).navigationRequest(NavigationKind.TILE, 1))
        assertEquals("tie", saved.navigationRequest(NavigationKind.TILE, -1)!!.targetId)
        // The swipe a strip commits only while its anchor is still the saved fullscreen tile.
        assertNull(saved.stripCommit("low", 1))
        assertEquals(saved.navigationRequest(NavigationKind.TILE, -1), saved.stripCommit("top", -1))
        val next = saved.navigationRequest(NavigationKind.TILE, 1)!!
        assertEquals("low", next.targetId)
        val moved = saved.applyNavigation(next)
        assertEquals("low", moved.fullscreenTileId)
        assertEquals("low", moved.focusedTileId)
        assertEquals("low", moved.tiles.last().id)
        assertEquals(
            saved.tiles.associate { it.id to it.bounds },
            moved.tiles.associate { it.id to it.bounds },
        )
        assertEquals(saved.viewport, moved.viewport)
        // No wrap at either end.
        assertNull(
            saved
                .copy(focusedTileId = "tie", fullscreenTileId = "tie")
                .navigationRequest(NavigationKind.TILE, -1),
        )
        assertNull(
            saved
                .copy(focusedTileId = "right", fullscreenTileId = "right")
                .navigationRequest(NavigationKind.TILE, 1),
        )
        // A stale origin never redirects.
        assertThrows(IllegalStateException::class.java) { moved.applyNavigation(next) }
        // The fullscreen tile and its neighbours stay pre-sized; the strip composes one neighbour
        // at a time.
        assertEquals(setOf("tie", "top", "low"), saved.fullscreenPresentationSet())
        assertEquals(
            setOf("tie", "top"),
            saved.copy(fullscreenTileId = "tie").fullscreenPresentationSet(),
        )
        assertEquals(
            setOf("low", "right"),
            saved.copy(fullscreenTileId = "right").fullscreenPresentationSet(),
        )
        assertTrue(saved.copy(fullscreenTileId = null).fullscreenPresentationSet().isEmpty())
        assertTrue(saved.copy(fullscreenTileId = "missing").fullscreenPresentationSet().isEmpty())
        assertEquals("low", saved.fullscreenNeighbour("top", 1))
        assertEquals("tie", saved.fullscreenNeighbour("top", -1))
        assertNull(saved.fullscreenNeighbour("tie", -1))
        assertNull(saved.fullscreenNeighbour("missing", 1))
        assertEquals(listOf("top"), saved.stripTiles("top", 0))
        assertEquals(listOf("top", "low"), saved.stripTiles("top", 1))
        assertEquals(listOf("right"), saved.stripTiles("right", 1))
        assertEquals(0, saved.stripSlot("top", 1, "top"))
        assertEquals(1, saved.stripSlot("top", 1, "low"))
        assertEquals(-1, saved.stripSlot("top", -1, "tie"))
        assertEquals("At rest", 0, saved.stripSlot("top", 0, "low"))
    }

    @Test
    fun edgeZonesShareTheDrawerGestureAndTheLeftEdgeWinsTheCorner() {
        assertEquals(32f, DRAWER_EDGE_DP)
        assertEquals(96f, KEYBOARD_PULL_DP)
        // A 400 x 300 px desktop with 32 px edges.
        assertEquals(EdgeZone.LEFT, edgeZone(32f, 100f, 300f, 32f, left = true, bottom = true))
        assertEquals(
            "The menu wins the corner",
            EdgeZone.LEFT,
            edgeZone(4f, 296f, 300f, 32f, left = true, bottom = true),
        )
        assertEquals(EdgeZone.BOTTOM, edgeZone(4f, 296f, 300f, 32f, left = false, bottom = true))
        assertEquals(EdgeZone.BOTTOM, edgeZone(200f, 268f, 300f, 32f, left = true, bottom = true))
        assertNull(edgeZone(33f, 267f, 300f, 32f, left = true, bottom = true))
        assertNull(edgeZone(200f, 296f, 300f, 32f, left = true, bottom = false))
        assertNull(edgeZone(4f, 100f, 300f, 32f, left = false, bottom = true))
        assertEquals(30f to 5f, EdgeZone.LEFT.along(30f, 5f))
        assertEquals("Up is the bottom pull's reveal", 30f to 5f, EdgeZone.BOTTOM.along(5f, -30f))
        // The unchanged drawer gesture, fed upward motion, pulls the keyboard open past half.
        val pull = DrawerGesture(96f, 10f, false)
        assertTrue(pull.peek(24f, false))
        val (along, across) = EdgeZone.BOTTOM.along(2f, -30f)
        assertTrue(pull.move(along, across, 1))
        assertEquals(54f, pull.reveal)
        assertEquals(true, pull.release(false, false))
        val short = DrawerGesture(96f, 10f, false).apply { peek(24f, false) }
        assertTrue(short.move(10f, 0f, 1))
        assertEquals(false, short.release(false, false))
    }

    @Test
    fun aTitleSwipeDragsTheStripPastTheSlopAndItsFingersLiftSettlesIt() {
        val from = DesktopPointer(0, 100f, 20f)
        fun at(x: Float, y: Float = 20f) = listOf(DesktopPointer(0, x, y))
        val swipe = TitleSwipe(from, 10f)
        assertEquals(TitleSwipeStep(null, 0, null), swipe.move(at(100f), at(100f), false, false))
        assertEquals(TitleSwipeStep(null, 0, null), swipe.move(at(108f), at(108f), false, false))
        // Past the slop, the move claims the strip (phase 0), and the next ones drag it (phase 1).
        assertEquals(TitleSwipeStep(15f, 0, null), swipe.move(at(115f), at(115f), false, false))
        assertEquals(TitleSwipeStep(40f, 1, null), swipe.move(at(140f), at(140f), false, false))
        assertEquals(
            TitleSwipeStep(40f, 1, TitleSwipeEnd.SETTLE),
            swipe.move(at(140f), listOf(), true, false),
        )
        // Mostly vertical motion claims nothing, and its lift leaves the strip as it is.
        val vertical = TitleSwipe(from, 10f)
        assertEquals(
            TitleSwipeStep(null, 0, null),
            vertical.move(at(115f, 40f), at(115f, 40f), false, false),
        )
        assertEquals(
            TitleSwipeStep(null, 0, TitleSwipeEnd.LIFT),
            vertical.move(at(115f, 40f), listOf(), true, false),
        )
        // Another finger stops the drag, and the swipe's own finger lifting settles the strip back.
        val two = TitleSwipe(from, 10f)
        assertEquals(TitleSwipeStep(30f, 0, null), two.move(at(130f), at(130f), false, false))
        val both = at(140f) + DesktopPointer(1, 300f, 200f)
        assertEquals(TitleSwipeStep(null, 1, null), two.move(both, both, false, false))
        assertEquals(
            TitleSwipeStep(null, 1, TitleSwipeEnd.BACK),
            two.move(both, listOf(both[1]), false, false),
        )
        // A cancel settles it back too.
        val cancelled = TitleSwipe(from, 10f)
        cancelled.move(at(130f), at(130f), false, false)
        assertEquals(
            TitleSwipeStep(30f, 1, TitleSwipeEnd.BACK),
            cancelled.move(at(130f), listOf(), true, true),
        )
    }

    @Test
    fun anEdgePullClaimsItsTouchOnlyByAPeekAndOpensWhatItRevealsPastHalf() {
        // A 400 x 300 px desktop at density 1, with 32 px edges: the drawer is 320 px wide.
        fun at(x: Float, y: Float, left: Boolean = true) =
            EdgePull.at(x, y, 400f, 300f, 1f, 10f, left, bottom = true)
        assertNull(at(100f, 100f))
        val drawer = at(4f, 100f)!!
        assertEquals(EdgeZone.LEFT, drawer.zone)
        assertEquals(EdgeStep.Follow(owns = false), drawer.move(6f, 100f, 1, false))
        assertTrue(drawer.peek(24f))
        // The peek's 24 px and the finger's 180 reveal 204 of the drawer's 320, past half.
        assertEquals(EdgeStep.Follow(owns = true), drawer.move(184f, 104f, 1, false))
        assertEquals(204f, drawer.gesture.reveal)
        assertEquals(EdgeStep.Lift(open = true, owned = true), drawer.move(184f, 104f, 0, false))
        // Motion past the slop before a peek hands the touch back.
        assertEquals(EdgeStep.HandBack(owned = false), at(4f, 100f)!!.move(30f, 100f, 1, false))
        // A touch something else took first never peeks, and its lift opens nothing.
        val vetoed = at(4f, 100f)!!.apply { veto() }
        assertFalse(vetoed.peek(24f))
        assertEquals(EdgeStep.Lift(open = null, owned = false), vetoed.move(4f, 100f, 0, false))
        // The bottom pull reveals upward, at most its 96 px.
        val pull = at(200f, 296f, left = false)!!
        assertEquals(EdgeZone.BOTTOM, pull.zone)
        assertTrue(pull.peek(24f))
        assertEquals(EdgeStep.Follow(owns = true), pull.move(200f, 96f, 1, false))
        assertEquals(96f, pull.gesture.reveal)
        // Another finger hands a claimed touch back, and a cancel opens nothing.
        assertEquals(EdgeStep.HandBack(owned = true), pull.move(200f, 96f, 2, false))
        val cancelled = at(200f, 296f, left = false)!!.apply { peek(24f) }
        assertEquals(
            EdgeStep.Lift(open = null, owned = true),
            cancelled.move(200f, 96f, 0, true),
        )
        // At density 2, the edges are 64 px, the pull reaches 192 px, and the drawer is 85% of the
        // desktop, under 320 dp.
        fun dense(x: Float, y: Float) = EdgePull.at(x, y, 400f, 300f, 2f, 10f, true, true)!!
        val densePull = dense(200f, 250f).apply { peek(48f) }
        assertEquals(EdgeZone.BOTTOM, densePull.zone)
        densePull.move(200f, 0f, 1, false)
        assertEquals(192f, densePull.gesture.reveal)
        val denseDrawer = dense(60f, 100f).apply { peek(48f) }
        assertEquals(EdgeZone.LEFT, denseDrawer.zone)
        denseDrawer.move(460f, 100f, 1, false)
        assertEquals(340f, denseDrawer.gesture.reveal)
    }

    @Test
    fun keyboardRequestFollowsFocusAndEndsOnlyWhenItsOwnTargetHides() {
        val request = SoftKeyboardRequest()
        assertFalse("Nothing to observe until requested", request.observe("a", false))
        assertFalse(request.observe("a", true))
        request.set(true)
        assertTrue(request.requested)
        assertFalse("Not yet shown for a", request.observe("a", false))
        assertFalse(request.observe("a", true))
        // A handoff to b hides the keyboard for a moment; b never had it, so nothing ends.
        assertFalse(request.observe("b", false))
        request.dismissed("b")
        assertTrue(request.requested)
        assertFalse(request.observe("b", true))
        // Hiding on b once shown there is the user's dismissal, after the grace period.
        assertTrue(request.observe("b", false))
        request.dismissed("a")
        assertTrue("Only for the same target", request.requested)
        request.dismissed("b")
        assertFalse(request.requested)
        assertTrue(IME_DISMISS_GRACE_MILLIS in 250L..1_000L)
        // No input target: the request waits, untouched.
        request.set(true)
        assertFalse(request.observe(null, false))
        request.dismissed(null)
        assertTrue(request.requested)
        assertFalse(request.observe("a", false))
        // A cleared request forgets where it was shown.
        assertFalse(request.observe("a", true))
        request.set(false)
        request.set(true)
        assertFalse(request.observe("a", false))
        // An interruption (no target for a while, or the window losing focus) is not a dismissal:
        // only a
        // hide after the keyboard is seen open again for the same target counts.
        request.set(true)
        assertFalse(request.observe("a", true))
        assertFalse(request.observe(null, false))
        assertFalse(request.observe("a", false))
        request.dismissed("a")
        assertTrue(request.requested)
        assertFalse(request.observe("a", true))
        request.windowFocus(true)
        assertTrue(request.observe("a", false))
        assertFalse(request.observe("a", true))
        request.windowFocus(false)
        assertFalse(request.observe("a", false))
        request.dismissed("a")
        assertTrue(request.requested)
        assertFalse(request.observe("a", true))
        assertTrue(request.observe("a", false))
        // A route over the desktop interrupts it too, however long the keyboard then stays hidden.
        assertFalse(request.observe("a", true))
        request.interrupted()
        assertFalse(request.observe("a", false))
        request.dismissed("a")
        assertTrue(request.requested)
    }

    @Test
    fun disconnectedNavigationIsDurableAndNeverResumesOwners() = runTest {
        val f = CollectionFixture(this, navigationCollection().copy(autoResume = false))
        f.owner.foregroundEntry(deliberate = false)
        runCurrent()
        val request = f.repo.saved.navigationRequest(NavigationKind.WINDOW, 1)!!
        val result = f.owner.navigate(request)
        runCurrent()
        assertTrue(result.await())
        assertEquals("b", f.repo.saved.focusedTileId)
        assertEquals(0, f.raw.openCalls)
        assertFalse(f.repo.saved.autoResume)
        val stale = f.owner.navigate(request)
        runCurrent()
        assertFalse(stale.await())
        assertEquals("b", f.repo.saved.focusedTileId)
        f.finish()
    }

    @Test
    fun failedPersistencePublishesNoNavigationAndQueuedExitRevokesIt() = runTest {
        val initial = navigationCollection().copy(autoResume = false)
        val f = CollectionFixture(this, initial)
        f.owner.foregroundEntry(deliberate = false)
        runCurrent()
        f.repo.writeFailure = java.io.IOException("Navigation disk full")
        val request = initial.navigationRequest(NavigationKind.WINDOW, 1)!!
        val failed = f.owner.navigate(request)
        runCurrent()
        assertFalse(failed.await())
        assertEquals(initial, f.owner.state.value.saved)
        assertEquals("Navigation disk full", f.owner.state.value.error)
        f.repo.writeFailure = null
        val pending = f.owner.navigate(request)
        f.owner.exit()
        runCurrent()
        assertFalse(pending.await())
        assertEquals("a", f.repo.saved.focusedTileId)
        assertEquals(0, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun navigationWaitsForSaveAndRevalidatesAfterQueuedEdits() = runTest {
        val f = CollectionFixture(this, navigationCollection().copy(autoResume = false))
        f.owner.foregroundEntry(deliberate = false)
        runCurrent()
        f.repo.writeGate = CompletableDeferred()
        f.repo.gateOnWrite = f.repo.writes + 1
        val request = f.repo.saved.navigationRequest(NavigationKind.WINDOW, 1)!!
        val result = f.owner.navigate(request)
        runCurrent()
        assertFalse(result.isCompleted)
        assertEquals("a", f.owner.state.value.saved!!.focusedTileId)
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertTrue(result.await())
        f.repo.writeGate = CompletableDeferred()
        f.repo.gateOnWrite = f.repo.writes + 1
        val next = f.repo.saved.navigationRequest(NavigationKind.WINDOW, -1)!!
        f.owner.setBounds("b", TileRect(20f, 20f, 400f, 300f), null)
        runCurrent()
        val stale = f.owner.navigate(next)
        runCurrent()
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertFalse(stale.await())
        assertEquals("b", f.repo.saved.focusedTileId)
        f.finish()
    }

    @Test
    fun exitDuringSuspendedPersistenceRejectsNavigationBeforeTransform() = runTest {
        val f = CollectionFixture(this, navigationCollection().copy(autoResume = false))
        f.owner.foregroundEntry(deliberate = false)
        runCurrent()
        f.repo.writeGate = CompletableDeferred()
        f.repo.gateOnWrite = f.repo.writes + 1
        val pending = f.owner.navigate(f.repo.saved.navigationRequest(NavigationKind.WINDOW, 1)!!)
        runCurrent()
        f.owner.exit()
        runCurrent()
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertFalse(pending.await())
        assertEquals("a", f.repo.saved.focusedTileId)
        assertEquals(0, f.raw.openCalls)
        f.finish()
    }
}
