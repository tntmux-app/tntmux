package com.tntmux.feature.desktop

import com.tntmux.core.model.TileRect
import com.tntmux.core.testing.CollectionFixture
import com.tntmux.core.testing.navigationCollection
import com.tntmux.core.workspace.NavigationKind
import com.tntmux.core.workspace.fullscreenNeighbour
import com.tntmux.core.workspace.navigationRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fullscreen's strip on the desktop: a tile between its neighbors, which drags move and a spring
 * settles.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FullscreenStripTest {
    @Test
    fun theStripFollowsSettlesLandsAndIsCaughtWithoutJumps() = runTest {
        val base = navigationCollection()
        val t = base.tiles.first()
        var saved =
            base.copy(
                tiles =
                    listOf(
                        t.copy(id = "a", bounds = TileRect(0f, 0f, 200f, 200f)),
                        t.copy(id = "b", windowId = 3u, bounds = TileRect(300f, 0f, 200f, 200f)),
                        t.copy(id = "c", windowId = 4u, bounds = TileRect(600f, 0f, 200f, 200f)),
                    ),
                focusedTileId = "a",
                fullscreenTileId = "a",
            )
        val commits = mutableListOf<Pair<String, Int>>()
        var saving: CompletableDeferred<Boolean>? = null
        val slides = mutableListOf<Triple<Float, Float, Float>>()
        var gate = CompletableDeferred<Unit>()
        var changes = 0
        // Each slide stops halfway until released, so a finger can catch it there.
        val strip =
            FullscreenStrip(
                "a",
                backgroundScope,
                64f,
                800f,
                { saved.fullscreenTileId },
                { id, direction -> saved.fullscreenNeighbour(id, direction) },
                { anchor, direction ->
                    commits += anchor to direction
                    saving
                },
                { changes++ },
            ) { from, to, velocity, onValue ->
                slides += Triple(from, to, velocity)
                onValue((from + to) / 2)
                gate.await()
                onValue(to)
            }
        strip.width = 400f
        fun release() {
            gate.complete(Unit)
            gate = CompletableDeferred()
            runCurrent()
        }
        fun state() = Triple(strip.anchor, strip.offset, strip.revealed)

        // A drag follows 1:1 and reveals the neighbour it moves toward; at rest the reveal stays;
        // an end resists. Each moves the layout.
        strip.swipe(-20f, 0)
        assertEquals(Triple("a", -20f, 1), state())
        assertEquals(1, changes)
        strip.swipe(-150f, 1)
        strip.swipe(0f, 1)
        assertEquals(Triple("a", 0f, 1), state())
        strip.swipe(100f, 1)
        assertEquals(Triple("a", rubberBand(100f, 400f), -1), state())
        // A slow release slides back; a finger catching it at the end continues without resisting
        // twice.
        strip.swipe(0f, 2)
        runCurrent()
        val halfway = rubberBand(100f, 400f) / 2
        assertEquals(halfway, strip.offset, .001f)
        strip.swipe(10f, 0)
        assertEquals(halfway, strip.offset, .001f)
        strip.swipe(0f, 3)
        runCurrent()
        release()
        assertEquals(Triple("a", 0f, 0), state())
        assertTrue(commits.isEmpty())

        // A committed release saves at once and lands only once both the slide and the save finish.
        saving = CompletableDeferred()
        strip.swipe(-30f, 0)
        strip.swipe(-250f, 1)
        strip.swipe(-900f, 2)
        runCurrent()
        assertEquals(listOf("a" to 1), commits)
        assertEquals(Triple(-250f, -400f, -900f), slides.last())
        // Steps, and a newer saved tile, wait while it slides.
        strip.step(1)
        strip.follow("c")
        assertEquals(listOf("a" to 1), commits)
        saved = saved.copy(focusedTileId = "b", fullscreenTileId = "b")
        release()
        assertEquals(Triple("a", -400f, 1), state())
        saving!!.complete(true)
        runCurrent()
        assertEquals(Triple("b", 0f, 0), state())

        // A refused commit, or a failed save, slides back.
        saving = null
        strip.step(1)
        runCurrent()
        release()
        assertEquals(Triple("b", 0f, 0), state())
        saving = CompletableDeferred()
        strip.step(-1)
        runCurrent()
        release()
        saving!!.complete(false)
        runCurrent()
        release()
        assertEquals(Triple("b", 0f, 0), state())
        assertEquals(listOf("a" to 1, "b" to 1, "b" to -1), commits)

        // A finger catches a strip whose save already landed on its new tile, right where it is.
        saving = CompletableDeferred()
        strip.step(1)
        runCurrent()
        saved = saved.copy(focusedTileId = "c", fullscreenTileId = "c")
        strip.swipe(-10f, 0)
        assertEquals(Triple("c", 200f, -1), state())
        strip.swipe(-50f, 1)
        assertEquals(Triple("c", 160f, -1), state())
        strip.swipe(0f, 3)
        runCurrent()
        release()
        assertEquals(Triple("c", 0f, 0), state())
        // One whose save has not landed stays on its own tile.
        saving = CompletableDeferred()
        strip.step(-1)
        runCurrent()
        strip.swipe(5f, 0)
        assertEquals(Triple("c", 200f, -1), state())
        strip.swipe(0f, 3)
        runCurrent()
        release()
        assertEquals(Triple("c", 0f, 0), state())

        // A tile saved elsewhere while one slides wins once it lands; with no fullscreen left, the
        // strip rests.
        saving = CompletableDeferred()
        strip.step(-1)
        runCurrent()
        saved = saved.copy(focusedTileId = "a", fullscreenTileId = "a")
        release()
        saving!!.complete(true)
        runCurrent()
        assertEquals(Triple("a", 0f, 0), state())
        strip.follow("a")
        strip.follow("b")
        assertEquals(Triple("b", 0f, 0), state())
        saving = null
        strip.swipe(-100f, 0)
        strip.swipe(0f, 3)
        runCurrent()
        saved = saved.copy(fullscreenTileId = null)
        release()
        assertEquals(Triple("b", 0f, 0), state())
        strip.cancel()
    }

    @Test
    fun oneNavigationAtATime() = runTest {
        val f = CollectionFixture(this, navigationCollection().copy(autoResume = false))
        f.owner.foregroundEntry(deliberate = false)
        runCurrent()
        val navigation = StripNavigation(f.owner, backgroundScope)
        assertNull(navigation.go(null))
        assertFalse(navigation.pending)
        f.repo.writeGate = CompletableDeferred()
        f.repo.gateOnWrite = f.repo.writes + 1
        val request = f.repo.saved.navigationRequest(NavigationKind.WINDOW, 1)!!
        val first = navigation.go(request)!!
        assertTrue(navigation.pending)
        assertNull("A second request while one saves is dropped", navigation.go(request))
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertTrue(first.await())
        runCurrent()
        assertFalse(navigation.pending)
        assertEquals("b", f.repo.saved.focusedTileId)
        f.finish()
    }

    @Test
    fun theSpringSettlesWithoutBouncingAndCarriesTheFingersSpeed() {
        // Compose's spring(StiffnessMediumLow): critically damped, unit mass.
        assertEquals(-250f to -900f, stripSpring(-250f, -400f, -900f, 0f))
        var last = 0f
        for (ms in 0..1_000 step 16) {
            val (x, _) = stripSpring(-250f, 0f, 0f, ms / 1000f)
            assertTrue("never past its goal: $x at $ms ms", x <= 0f)
            assertTrue("always toward it", x >= last || ms == 0)
            last = x
        }
        // At rest about when Compose's spring ends (two thirds of a second from a whole tile), not
        // before.
        fun rests(seconds: Float) =
            stripSpring(-400f, 0f, 0f, seconds).let { (x, v) -> stripRests(x, v) }
        assertFalse(rests(.6f))
        assertTrue(rests(.7f))
        assertFalse("not while passing its goal", stripRests(0f, -900f))
        // Flung toward its goal, it gets there sooner than from rest.
        assertTrue(
            stripSpring(-250f, -400f, -900f, .1f).first < stripSpring(-250f, -400f, 0f, .1f).first,
        )
    }
}
