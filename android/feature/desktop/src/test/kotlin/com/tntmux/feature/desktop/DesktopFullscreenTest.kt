package com.tntmux.feature.desktop

import android.graphics.Insets
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.widget.FrameLayout
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.size
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.bottom
import androidx.compose.ui.test.height
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.scale
import androidx.compose.ui.test.width
import com.tntmux.core.connections.toCore
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.workspace.OutputVisibility
import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.toCore
import com.tntmux.ffi.WindowGrid
import com.tntmux.terminal.termlib.fullEditorForTesting
import com.tntmux.terminal.termlib.softKeyboardShowsForTesting
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Real Compose semantics/actions on one pinned, offline local Android runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class DesktopFullscreenTest : DesktopComposeHostTest() {
    @Test
    fun aSlowTitleSwipePastHalfWidthBringsTheNextTileIntoFocus() =
        inFullscreen("a") {
            val activeFit = fittedGrid("a", 42u)
            val savedB = f.repo.saved.tiles.first { it.id == "b" }.grid!!.toCore()
            // Entering fullscreen fits only the active tile; unvisited swipe neighbor b stays
            // passive without pre-resizing until the user actually swipes to it.
            idle(1_000)
            assertTrue(
                "unvisited neighbor b is not pre-resized to fullscreen",
                compose.runOnUiThread { connection(43u).windowSizes.isEmpty() },
            )
            assertTrue(activeFit != savedB)
            touch(MotionEvent.ACTION_DOWN, Triple(0, 200f, 12f))
            idle(16)
            touch(MotionEvent.ACTION_MOVE, Triple(0, 190f, 12f))
            frame()
            assertEquals(
                "within the slop, nothing",
                listOf("a" to PixelRect(0, 0, 400, 302)),
                shown(),
            )
            idle(16)
            touch(MotionEvent.ACTION_MOVE, Triple(0, 170f, 12f))
            frame()
            assertEquals(
                listOf("a" to PixelRect(-30, 0, 400, 302), "b" to PixelRect(370, 0, 400, 302)),
                shown(),
            )
            idle(16)
            touch(MotionEvent.ACTION_MOVE, Triple(0, -50f, 12f))
            frame()
            assertEquals(
                listOf("a" to PixelRect(-250, 0, 400, 302), "b" to PixelRect(150, 0, 400, 302)),
                shown(),
            )
            idle(200)
            touch(MotionEvent.ACTION_MOVE, Triple(0, -50f, 12f))
            touch(MotionEvent.ACTION_UP, Triple(0, -50f, 12f))
            compose.waitUntil(2_000) {
                frame()
                fullscreen() == "b"
            }
            idle(1_500)
            assertEquals(listOf("b" to PixelRect(0, 0, 400, 302)), shown())
            assertEquals("focus follows", "b", f.repo.saved.focusedTileId)
        }

    @Test
    fun aShortSlowTitleSwipeReturnsAndKeepsTheNeighbourWatching() =
        inFullscreen("b") {
            titleSwipe(30f, 60f, 90f)
            idle(1_500)
            // Meanwhile, tile a sat beside b with its left edge off screen, and it stayed watched
            // whole throughout.
            assertNull(compose.runOnUiThread { f.owner.controller("a")!!.outputRate.value })
            assertEquals(listOf("b" to PixelRect(0, 0, 400, 302)), shown())
            assertEquals("b", fullscreen())
        }

    @Test
    fun draggingBeyondTheLastTileResistsAndReturns() =
        inFullscreen("b") {
            touch(MotionEvent.ACTION_DOWN, Triple(0, 300f, 12f))
            idle(16)
            touch(MotionEvent.ACTION_MOVE, Triple(0, 270f, 12f))
            idle(16)
            touch(MotionEvent.ACTION_MOVE, Triple(0, 100f, 12f))
            frame()
            assertEquals(
                listOf("b" to PixelRect(-Math.round(rubberBand(200f, 400f)), 0, 400, 302)),
                shown(),
            )
            idle(200)
            touch(MotionEvent.ACTION_MOVE, Triple(0, 100f, 12f))
            touch(MotionEvent.ACTION_UP, Triple(0, 100f, 12f))
            idle(1_500)
            assertEquals(listOf("b" to PixelRect(0, 0, 400, 302)), shown())
            assertEquals("b", fullscreen())
        }

    @Test
    fun aTitleFlingSwitchesTilesBeforeHalfWidth() =
        inFullscreen("b") {
            titleSwipe(30f, 60f, 90f, pause = 0)
            compose.waitUntil(2_000) {
                frame()
                fullscreen() == "a"
            }
            idle(1_500)
            assertEquals(listOf("a" to PixelRect(0, 0, 400, 302)), shown())
        }

    @Test
    fun twoFingersOverTheTerminalCanSwipeToTheNextTile() =
        inFullscreen("a") {
            // A new fullscreen fit replaces the terminal beneath a gesture, cancelling it.
            fittedGrid("a", 42u)
            frame()
            touch(MotionEvent.ACTION_DOWN, Triple(0, 250f, 150f))
            touch(
                MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 250f, 150f),
                Triple(1, 300f, 150f),
                index = 1,
            )
            for (dx in listOf(-30f, -120f, -250f)) {
                idle(16)
                touch(
                    MotionEvent.ACTION_MOVE,
                    Triple(0, 250f + dx, 150f),
                    Triple(1, 300f + dx, 150f),
                )
            }
            frame()
            assertEquals(
                listOf("a" to PixelRect(-250, 0, 400, 302), "b" to PixelRect(150, 0, 400, 302)),
                shown(),
            )
            idle(200)
            touch(MotionEvent.ACTION_MOVE, Triple(0, 0f, 150f), Triple(1, 50f, 150f))
            touch(
                MotionEvent.ACTION_POINTER_UP,
                Triple(0, 0f, 150f),
                Triple(1, 50f, 150f),
                index = 1,
            )
            touch(MotionEvent.ACTION_UP, Triple(0, 0f, 150f))
            compose.waitUntil(2_000) {
                frame()
                fullscreen() == "b"
            }
            idle(1_500)
        }

    @Test
    fun aTitleSwipeWaitsForItsSaveBeforeAnotherSwipeCanStart() =
        inFullscreen("b") {
            compose.runOnUiThread {
                f.repo.gateOnWrite = f.repo.writes + 1
                f.repo.writeGate = CompletableDeferred()
            }
            titleSwipe(30f, 60f, 90f, pause = 0)
            frame()
            titleSwipe(30f, 60f, pause = 0)
            idle(1_500)
            // The first slid all the way and waits for its save: a second, let through, would have
            // slid it back.
            assertEquals(
                listOf("b" to PixelRect(400, 0, 400, 302), "a" to PixelRect(0, 0, 400, 302)),
                shown(),
            )
            compose.runOnUiThread { f.repo.writeGate!!.complete(Unit) }
            compose.waitUntil(2_000) {
                frame()
                fullscreen() == "a"
            }
            idle(1_500)
            assertEquals(listOf("a" to PixelRect(0, 0, 400, 302)), shown())
        }

    @Test
    fun leavingAndReenteringFullscreenInOneFrameSendsItsFitAgain() =
        inFullscreen("a") {
            val before = fittedGrid("a", 42u)
            val toggled = compose.runOnUiThread {
                listOf(f.owner.fullscreen(null), f.owner.fullscreen("a"))
            }
            compose.waitUntil(2_000) {
                frame()
                compose.runOnUiThread {
                    toggled.all { it.isCompleted } &&
                        !f.owner.controller("a")!!.gridUpdate.value.pending
                }
            }
            runBlocking { toggled.forEach { assertTrue(it.await()) } }
            idle(500)
            assertEquals(
                before,
                compose.runOnUiThread { connection(42u).windowSizes.last().second },
            )
        }

    @Test
    fun pinchesSetEachTilesTextScaleAndNeighboursKeepTheirFitAcrossSwipes() =
        inFullscreen("a") {
            val before = fittedGrid("a", 42u)
            val connection = connection(42u)
            spread()
            compose.waitUntil(2_000) {
                frame()
                compose.runOnUiThread { connection.windowSizes.last().second } != before
            }
            val scaled = compose.runOnUiThread { connection.windowSizes.last().second!! }
            assertTrue("fewer columns: $scaled from $before", scaled.columns < before.columns)
            assertTrue("fewer rows: $scaled from $before", scaled.rows < before.rows)
            assertEquals(mapOf("a" to 2f), scales())
            assertEquals("a", fullscreen())
            // Pinches multiply it, to four times at most.
            repeat(2) {
                spread()
                frame()
            }
            assertEquals(mapOf("a" to 4f), scales())
            compose.waitUntil(2_000) {
                frame()
                compose.runOnUiThread { connection.windowSizes.last().second } != scaled
            }
            val quadrupled = compose.runOnUiThread { connection.windowSizes.last().second!! }
            val sent = compose.runOnUiThread { connection.windowSizes.size }
            // A swipe keeps it for when a shows again, and b starts at its own size; b's pinch is
            // its own.
            titleSwipe(-30f, -60f, -90f, pause = 0)
            compose.waitUntil(2_000) {
                frame()
                fullscreen() == "b"
            }
            frame()
            assertEquals(mapOf("a" to 4f), scales())
            assertEquals(
                "a, a neighbour now, keeps its fit",
                quadrupled,
                compose.runOnUiThread { connection.windowSizes.last().second },
            )
            spread()
            frame()
            assertEquals(mapOf("a" to 4f, "b" to 2f), scales())

            titleSwipe(30f, 60f, 90f, pause = 0)
            compose.waitUntil(2_000) {
                frame()
                fullscreen() == "a"
            }
            idle(1_500)
            assertEquals(quadrupled, compose.runOnUiThread { connection.windowSizes.last().second })
            assertEquals(
                "a's tmux window was never resized meanwhile",
                sent,
                compose.runOnUiThread { connection.windowSizes.size },
            )
            assertEquals(mapOf("a" to 4f, "b" to 2f), scales())
        }

    @Test
    fun aSecondFingerCancelsTheTitleSwipeWhicheverFingerLiftsFirst() =
        inFullscreen("b") {
            touch(MotionEvent.ACTION_DOWN, Triple(0, 200f, 12f))
            idle(16)
            touch(MotionEvent.ACTION_MOVE, Triple(0, 240f, 12f))
            touch(
                MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 240f, 12f),
                Triple(1, 100f, 150f),
                index = 1,
            )
            idle(16)
            touch(MotionEvent.ACTION_MOVE, Triple(0, 400f, 12f), Triple(1, 100f, 150f))
            touch(
                MotionEvent.ACTION_POINTER_UP,
                Triple(0, 400f, 12f),
                Triple(1, 100f, 150f),
                index = 1,
            )
            touch(MotionEvent.ACTION_UP, Triple(0, 400f, 12f))
            idle(1_500)
            assertEquals(listOf("b" to PixelRect(0, 0, 400, 302)), shown())
            // Its own finger lifting first, with another still down, ends it there (three fingers'
            // below).
            touch(MotionEvent.ACTION_DOWN, Triple(0, 200f, 12f))
            idle(16)
            touch(MotionEvent.ACTION_MOVE, Triple(0, 240f, 12f))
            touch(
                MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 240f, 12f),
                Triple(1, 100f, 150f),
                index = 1,
            )
            idle(16)
            touch(MotionEvent.ACTION_MOVE, Triple(0, 400f, 12f), Triple(1, 100f, 150f))
            touch(
                MotionEvent.ACTION_POINTER_UP,
                Triple(0, 400f, 12f),
                Triple(1, 100f, 150f),
                index = 0,
            )
            touch(MotionEvent.ACTION_MOVE, Triple(1, 110f, 150f))
            touch(MotionEvent.ACTION_UP, Triple(1, 110f, 150f))
            idle(1_500)
            assertEquals(listOf("b" to PixelRect(0, 0, 400, 302)), shown())
        }

    @Test
    fun cancellingATitleSwipeOrHidingTheDesktopKeepsItsTile() =
        inFullscreen("b") {
            touch(MotionEvent.ACTION_DOWN, Triple(0, 200f, 12f))
            idle(16)
            touch(MotionEvent.ACTION_MOVE, Triple(0, 400f, 12f))
            touch(MotionEvent.ACTION_CANCEL, Triple(0, 400f, 12f))
            idle(1_500)
            assertEquals(listOf("b" to PixelRect(0, 0, 400, 302)), shown())
            touch(MotionEvent.ACTION_DOWN, Triple(0, 200f, 12f))
            idle(16)
            touch(MotionEvent.ACTION_MOVE, Triple(0, 400f, 12f))
            frame()
            compose.runOnUiThread { view.shown = false }
            idle(1_500)
            compose.runOnUiThread { view.shown = true }
            frame()
            assertEquals(listOf("b" to PixelRect(0, 0, 400, 302)), shown())
            assertEquals("b", fullscreen())
        }

    @Test
    fun aTitleSwipeDoesNotChangeTilesDuringAPaneEdit() =
        inFullscreen("b") {
            fittedGrid("b", 43u)
            val controller = f.owner.controller("b")!!
            compose.runOnUiThread { controller.setPaneEditMode(PaneEditMode.REARRANGE) }
            frame()
            assertEquals(PaneEditMode.REARRANGE, controller.paneEditMode.value)
            titleSwipe(30f, 60f, 90f, pause = 0)
            idle(1_500)
            assertEquals("b", fullscreen())
            compose.runOnUiThread { f.owner.controller("b")!!.setPaneEditMode(PaneEditMode.NONE) }
            frame()
        }

    @Test
    fun aTwoFingerSwipeWaitsForThePendingSwipesSave() =
        inFullscreen("b") {
            compose.runOnUiThread {
                f.repo.gateOnWrite = f.repo.writes + 1
                f.repo.writeGate = CompletableDeferred()
            }
            titleSwipe(30f, 60f, 90f, pause = 0)
            frame()
            touch(MotionEvent.ACTION_DOWN, Triple(0, 150f, 150f))
            touch(
                MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 150f, 150f),
                Triple(1, 200f, 150f),
                index = 1,
            )
            idle(16)
            touch(
                MotionEvent.ACTION_MOVE,
                Triple(0, 200f, 150f),
                Triple(1, 250f, 150f),
            )
            idle(16)
            touch(
                MotionEvent.ACTION_MOVE,
                Triple(0, 300f, 150f),
                Triple(1, 350f, 150f),
            )
            touch(
                MotionEvent.ACTION_POINTER_UP,
                Triple(0, 300f, 150f),
                Triple(1, 350f, 150f),
                index = 1,
            )
            touch(MotionEvent.ACTION_UP, Triple(0, 300f, 150f))
            idle(1_500)
            assertEquals(
                listOf("b" to PixelRect(400, 0, 400, 302), "a" to PixelRect(0, 0, 400, 302)),
                shown(),
            )
            compose.runOnUiThread { f.repo.writeGate!!.complete(Unit) }
            compose.waitUntil(2_000) {
                frame()
                fullscreen() == "a"
            }
            idle(1_500)
            assertEquals(listOf("a" to PixelRect(0, 0, 400, 302)), shown())
        }

    @Test
    fun showingTheKeyboardRefitsTheFullscreenTilesRows() =
        inFullscreen("b") {
            spread()
            frame()
            val open = fittedGrid("b", 43u)
            val other = connection(43u)
            compose.runOnUiThread {
                activity
                    .get()
                    .window
                    .decorView
                    .dispatchApplyWindowInsets(
                        android.view.WindowInsets.Builder()
                            .setInsets(
                                android.view.WindowInsets.Type.ime(),
                                android.graphics.Insets.of(0, 0, 0, 120),
                            )
                            .setVisible(android.view.WindowInsets.Type.ime(), true)
                            .build(),
                    )
            }
            compose.waitUntil(2_000) {
                frame()
                compose.runOnUiThread { other.windowSizes.last().second } != open
            }
            val shrunk = compose.runOnUiThread { other.windowSizes.last().second!! }
            assertTrue("fewer rows above the keyboard: $shrunk from $open", shrunk.rows < open.rows)
            assertEquals(open.columns, shrunk.columns)
        }

    @Test
    fun threeFingersTakeOverATitleSwipeAndLeavingFullscreenRestoresTextSize() =
        inFullscreen("a") {
            compose.runOnUiThread { f.owner.scaleFullscreen("a", 4f) }
            runBlocking { withTimeout(3_000) { assertTrue(f.owner.fullscreen("b").await()) } }
            frame()
            spread()
            frame()
            assertEquals(mapOf("a" to 4f, "b" to 2f), scales())
            keyboard(true)
            fittedGrid("b", 43u)
            frame()
            touch(MotionEvent.ACTION_DOWN, Triple(0, 200f, 12f))
            idle(16)
            touch(MotionEvent.ACTION_MOVE, Triple(0, 240f, 12f))
            touch(
                MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 240f, 12f),
                Triple(1, 100f, 100f),
                index = 1,
            )
            touch(
                MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 240f, 12f),
                Triple(1, 100f, 100f),
                Triple(2, 300f, 100f),
                index = 2,
            )
            idle(16)
            touch(
                MotionEvent.ACTION_MOVE,
                Triple(0, 270f, 40f),
                Triple(1, 130f, 130f),
                Triple(2, 330f, 130f),
            )
            touch(
                MotionEvent.ACTION_MOVE,
                Triple(0, 290f, 60f),
                Triple(1, 150f, 150f),
                Triple(2, 350f, 150f),
            )
            // The title's finger lifts first; the others go on.
            touch(
                MotionEvent.ACTION_POINTER_UP,
                Triple(0, 290f, 60f),
                Triple(1, 150f, 150f),
                Triple(2, 350f, 150f),
                index = 0,
            )
            touch(
                MotionEvent.ACTION_MOVE,
                Triple(1, 160f, 150f),
                Triple(2, 360f, 150f),
            )
            touch(
                MotionEvent.ACTION_POINTER_UP,
                Triple(1, 160f, 150f),
                Triple(2, 360f, 150f),
                index = 1,
            )
            touch(MotionEvent.ACTION_UP, Triple(1, 160f, 150f))
            compose.waitUntil(2_000) {
                frame()
                fullscreen() == null
            }
            // Leaving fullscreen returns every tile to its desktop size.
            frame()
            assertEquals(emptyMap<String, Float>(), scales())
        }

    @Test
    fun reattachingResumesBothFullscreenTilesAndRoutesInputOnce() =
        inFullscreen("a") {
            fittedGrid("a", 42u)
            val active = connection(42u)
            val neighbour = connection(43u)
            fun bothPaused() =
                listOf(active, neighbour).all {
                    it.outputWindows.isNotEmpty() && it.outputWindows.last() == null
                }
            compose.waitUntil(3_000) {
                frame()
                active.outputWindows.lastOrNull() != null &&
                    neighbour.outputWindows.lastOrNull() != null
            }
            val parent = compose.runOnUiThread {
                (view.parent as FrameLayout).also { it.removeView(view) }
            }
            idle(OutputVisibility.HIDDEN_GRACE_MILLIS + 1_000)
            compose.waitUntil(3_000) {
                frame()
                bothPaused()
            }
            compose.runOnUiThread { parent.addView(view) }
            compose.waitUntil(3_000) {
                frame()
                active.outputWindows.lastOrNull() != null &&
                    neighbour.outputWindows.lastOrNull() != null &&
                    compose.runOnUiThread { textEditor()?.isFocused == true }
            }
            compose.runOnUiThread {
                val editor = checkNotNull(textEditor())
                editor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_X))
                editor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_X))
            }
            compose.waitUntil(2_000) {
                frame()
                active.inputs.isNotEmpty()
            }
            compose.runOnUiThread { view.release() }
            idle(OutputVisibility.HIDDEN_GRACE_MILLIS + 1_000)
            compose.waitUntil(3_000) {
                frame()
                bothPaused()
            }
            assertEquals(
                listOf(7uL to "x"),
                active.inputs.map { (paneId, bytes) -> paneId to bytes.decodeToString() },
            )
            assertTrue(neighbour.inputs.isEmpty())
        }

    private fun inFullscreen(tile: String, block: FullscreenDesktop.() -> Unit) {
        val desktop = FullscreenDesktop()
        try {
            desktop.start(tile)
            desktop.block()
        } finally {
            desktop.close()
        }
    }

    /** Tiles a and b each show two panes, so either can enter pane editing. */
    private inner class FullscreenDesktop {
        val f =
            SavedWorkspaceFixture(
                desktopCollection(),
                native = true,
                transformSnapshot = { screen ->
                    screen.copy(
                        windows =
                            screen.windows.map { w ->
                                w.copy(
                                    layoutToken = "split",
                                    width = 80u,
                                    height = 24u,
                                    panes =
                                        listOf(
                                            w.panes.single().copy(width = 39u),
                                            w.panes.single().copy(id = 8u, x = 40u, width = 40u),
                                        ),
                                )
                            },
                    )
                },
            )

        lateinit var view: DesktopView

        fun start(tile: String) {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        FrameLayout(activity.get()).apply {
                            addView(view, FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            runBlocking { assertTrue(f.owner.fullscreen(tile).await()) }
            frame()
            assertEquals(listOf(tile to PixelRect(0, 0, 400, 302)), shown())
        }

        fun close() = compose.runOnIdle {
            f.repo.writeGate?.complete(Unit)
            if (::view.isInitialized) view.release()
            activity.get().setContent {}
            f.close()
        }

        fun frame() = idle(16)

        fun touch(action: Int, vararg fingers: Triple<Int, Float, Float>, index: Int = 0) =
            touchView(view, action, *fingers, index = index)

        fun shown() = compose.runOnUiThread {
            view.scene.value.layout!!.tiles.map { it.tile.id to it.rect }
        }

        fun fullscreen() = f.repo.saved.fullscreenTileId

        fun scales() = compose.runOnUiThread { f.owner.state.value.fullscreenScales }

        fun connection(session: ULong) =
            f.raw.connections.first { it.snapshots.first().sessionId == session }

        fun fittedGrid(tile: String, session: ULong): WindowGrid {
            val controller = f.owner.controller(tile)!!
            val resized = connection(session)
            settleGrid(controller) {
                val grid = resized.windowSizes.lastOrNull()?.second
                grid != null && it.frame.value?.grid?.toCore() == grid
            }
            return compose.runOnUiThread { resized.windowSizes.last().second!! }
        }

        // Robolectric's velocity tracker needs a stationary sample to distinguish a slow release.
        fun titleSwipe(vararg steps: Float, pause: Long = 200) {
            touch(MotionEvent.ACTION_DOWN, Triple(0, 200f, 12f))
            for (dx in steps) {
                idle(16)
                touch(MotionEvent.ACTION_MOVE, Triple(0, 200f + dx, 12f))
            }
            if (pause > 0) {
                idle(pause)
                touch(MotionEvent.ACTION_MOVE, Triple(0, 200f + steps.last(), 12f))
            }
            touch(MotionEvent.ACTION_UP, Triple(0, 200f + steps.last(), 12f))
        }

        fun spread() {
            touch(MotionEvent.ACTION_DOWN, Triple(0, 180f, 150f))
            touch(
                MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 180f, 150f),
                Triple(1, 220f, 150f),
                index = 1,
            )
            for (spread in listOf(40f, 60f, 80f)) {
                idle(16)
                touch(
                    MotionEvent.ACTION_MOVE,
                    Triple(0, 200f - spread / 2, 150f),
                    Triple(1, 200f + spread / 2, 150f),
                )
            }
            touch(
                MotionEvent.ACTION_POINTER_UP,
                Triple(0, 160f, 150f),
                Triple(1, 240f, 150f),
                index = 1,
            )
            touch(MotionEvent.ACTION_UP, Triple(0, 160f, 150f))
        }
    }

    @Test
    fun fullscreenKeepsItsTextSizeWhileTheViewportRefits() {
        val saved = desktopCollection()
        val grid = TerminalGrid(80, 25)
        val textDp = 16f
        val tile = saved.tiles.first().copy(grid = grid, textSize = TileTextSize(textDp, grid))
        val fixture =
            SavedWorkspaceFixture(
                saved.copy(tiles = listOf(tile)),
                preferences = SavedPreferences(extraKeys = emptyList(), keysWithoutKeyboard = true),
                native = true,
            )
        var desktop: DesktopView? = null
        var heldResize: CompletableDeferred<Unit>? = null
        val expectedFont = textDp * activity.get().resources.displayMetrics.density

        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }

        fun measuredWindow(): WindowRenderMetrics? = compose.runOnUiThread {
            checkNotNull(desktop).scene.value.tiles[tile.id]?.metrics
        }

        fun metrics() = checkNotNull(measuredWindow())

        fun mount(width: Int, height: Int) = compose.runOnUiThread {
            desktop?.release()
            val view = testDesktopView(activity.get(), fixture.owner)
            desktop = view
            activity
                .get()
                .setContentView(
                    FrameLayout(activity.get()).apply {
                        addView(view, FrameLayout.LayoutParams(width, height))
                    },
                )
            view.shown = true
        }

        fun ime(bottom: Int) = compose.runOnUiThread {
            val ime = WindowInsets.Type.ime()
            activity
                .get()
                .window
                .decorView
                .dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setInsets(ime, Insets.of(0, 0, 0, bottom))
                        .setVisible(ime, bottom > 0)
                        .build(),
                )
        }

        try {
            mount(320, 380)
            compose.runOnUiThread {
                fixture.owner.foregroundEntry(deliberate = false)
                fixture.owner.resume()
            }
            compose.waitUntil(3_000) {
                frame()
                fixture.owner.controller(tile.id)?.state?.value is TerminalUiState.Live
            }
            val controller = checkNotNull(fixture.owner.controller(tile.id))
            val connection = fixture.raw.connections.single()
            runBlocking {
                withTimeout(3_000) { assertTrue(fixture.owner.fullscreen(tile.id).await()) }
            }
            // The grid that tmux was last asked for, which fullscreen's fit is while it shows.
            fun sent() = compose.runOnUiThread { connection.windowSizes.last().second }
            settleGrid(controller) { it.frame.value?.grid != tile.grid }
            frame()
            val portrait = metrics()
            assertEquals(expectedFont, portrait.fontPixels, 0f)
            assertEquals(portrait.grid.toCore(), sent())

            // Take just enough height for one fewer row. Hold the grid update to inspect the frame
            // with the new viewport while the previous grid is still drawn.
            val occlusion =
                portrait.viewportHeight - (portrait.cellHeight * portrait.grid.rows).toInt() + 1
            val gate = CompletableDeferred<Unit>()
            heldResize = gate
            compose.runOnUiThread { connection.sizeGate = gate }
            ime(occlusion)
            compose.waitUntil(3_000) {
                frame()
                metrics().viewportHeight < portrait.viewportHeight &&
                    sent()?.rows?.toInt() == portrait.grid.rows - 1
            }
            val pending = metrics()
            assertTrue(controller.gridUpdate.value.pending)
            assertEquals(portrait.grid, pending.grid)
            assertEquals(expectedFont, pending.fontPixels, 0f)

            gate.complete(Unit)
            settleGrid(controller) { it.frame.value?.grid?.toCore() == sent() }
            frame()
            assertEquals(portrait.grid.rows - 1, metrics().grid.rows)
            assertEquals(expectedFont, metrics().fontPixels, 0f)
            ime(0)
            settleGrid(controller) { it.frame.value?.grid == portrait.grid }
            frame()
            assertEquals(portrait, metrics())

            // A fullscreen pinch sets a temporary scale. Rotate the viewport with the IME visible.
            val scale = 1.25f
            compose.runOnUiThread { fixture.owner.scaleFullscreen(tile.id, scale) }
            ime(60)
            settleGrid(controller) {
                it.frame.value?.grid.let { grid ->
                    grid != portrait.grid && grid?.toCore() == sent()
                }
            }
            frame()
            val scaled = metrics()
            assertEquals(expectedFont * scale, scaled.fontPixels, 0f)
            compose.runOnUiThread {
                checkNotNull(desktop).layoutParams = FrameLayout.LayoutParams(400, 270)
            }
            settleGrid(controller) {
                it.frame.value?.grid.let { grid -> grid != scaled.grid && grid?.toCore() == sent() }
            }
            frame()
            val landscape = metrics()
            assertTrue(landscape.viewportWidth > scaled.viewportWidth)
            assertTrue(landscape.viewportHeight < scaled.viewportHeight)
            assertEquals(expectedFont * scale, landscape.fontPixels, 0f)

            // Activity recreation replaces the view while keeping the workspace and its temporary
            // scale.
            mount(400, 270)
            compose.waitUntil(3_000) {
                frame()
                measuredWindow() != null
            }
            settleGrid(controller) {
                it.frame.value?.grid.let { grid -> grid != tile.grid && grid?.toCore() == sent() }
            }
            frame()
            val recreated = metrics()
            assertEquals(landscape.viewportWidth, recreated.viewportWidth)
            assertEquals(sent(), recreated.grid.toCore())
            assertEquals(expectedFont * scale, recreated.fontPixels, 0f)
            assertEquals(tile.grid, fixture.repo.saved.tiles.single().grid)
        } finally {
            compose.runOnIdle {
                heldResize?.complete(Unit)
                desktop?.release()
                activity.get().setContent {}
                fixture.close()
            }
        }
    }

    @Config(shadows = [DesktopKeyboardTest.RecordingInputMethodManager::class])
    @Test
    fun dismissingTheKeyboardInFullscreenDoesNotReopenWhenTheGridResizes() {
        val saved = desktopCollection()
        val grid = TerminalGrid(80, 25)
        val tile = saved.tiles.first().copy(grid = grid, textSize = TileTextSize(16f, grid))
        val fixture =
            SavedWorkspaceFixture(
                saved.copy(tiles = listOf(tile)),
                preferences = SavedPreferences(extraKeys = emptyList(), keysWithoutKeyboard = true),
                native = true,
            )
        var desktop: DesktopView? = null

        fun frame(ms: Long = 40) = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        }

        fun ime(bottom: Int) = compose.runOnUiThread {
            val ime = WindowInsets.Type.ime()
            activity
                .get()
                .window
                .decorView
                .dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setInsets(ime, Insets.of(0, 0, 0, bottom))
                        .setVisible(ime, bottom > 0)
                        .build(),
                )
        }

        try {
            compose.runOnUiThread {
                val view = testDesktopView(activity.get(), fixture.owner)
                desktop = view
                activity
                    .get()
                    .setContentView(
                        FrameLayout(activity.get()).apply {
                            addView(view, FrameLayout.LayoutParams(320, 380))
                        },
                    )
                view.shown = true
                fixture.owner.foregroundEntry(deliberate = false)
                fixture.owner.resume()
            }
            compose.waitUntil(3_000) {
                frame()
                fixture.owner.controller(tile.id)?.state?.value is TerminalUiState.Live
            }
            val controller = checkNotNull(fixture.owner.controller(tile.id))
            val connection = fixture.raw.connections.single()
            runBlocking {
                withTimeout(3_000) { assertTrue(fixture.owner.fullscreen(tile.id).await()) }
            }
            settleGrid(controller) { it.frame.value?.grid != tile.grid }
            frame()
            val fullGrid = checkNotNull(controller.frame.value?.grid)

            // Open the keyboard in fullscreen and let the grid shrink above it.
            val view = checkNotNull(desktop)
            compose.runOnUiThread { view.softKeyboardRequested = true }
            ime(120)
            settleGrid(controller) {
                val shrunk = it.frame.value?.grid
                shrunk != null && shrunk.rows < fullGrid.rows
            }
            frame()
            assertTrue(compose.runOnUiThread { view.softKeyboardRequested })
            val emulatorBefore = compose.runOnUiThread {
                controller.frame.value!!.panes.single().engine.emulator.value
            }
            val showsBefore = compose.runOnUiThread { view.glView.softKeyboardShowsForTesting() }
            DesktopKeyboardTest.RecordingInputMethodManager.calls.clear()

            // Dismissing the keyboard expands the fullscreen grid after 250 ms, before the 500 ms
            // dismissal grace expires. The same-pane reseed must neither reopen nor restart the
            // keyboard.
            ime(0)
            settleGrid(controller) { it.frame.value?.grid == fullGrid }
            frame()
            val emulatorAfter = compose.runOnUiThread {
                controller.frame.value!!.panes.single().engine.emulator.value
            }
            assertNotSame(
                "fullscreen resize must reseed the emulator",
                emulatorBefore,
                emulatorAfter,
            )
            assertTrue(
                "reseed must land while the dismissal grace is still pending",
                compose.runOnUiThread { view.softKeyboardRequested },
            )
            assertEquals(
                "same-pane reseed must not reopen a dismissed keyboard",
                showsBefore,
                compose.runOnUiThread { view.glView.softKeyboardShowsForTesting() },
            )
            assertEquals(
                "same-pane reseed must not restart input",
                0,
                DesktopKeyboardTest.RecordingInputMethodManager.calls.count { it == "restart" },
            )
            // After the dismissal grace passes, the request ends cleanly and stays off.
            frame(IME_DISMISS_GRACE_MILLIS + 100)
            assertFalse(compose.runOnUiThread { view.softKeyboardRequested })
            assertEquals(
                showsBefore,
                compose.runOnUiThread { view.glView.softKeyboardShowsForTesting() },
            )
            assertEquals(
                0,
                DesktopKeyboardTest.RecordingInputMethodManager.calls.count { it == "restart" },
            )
            assertEquals(
                fullGrid.toCore(),
                compose.runOnUiThread { connection.windowSizes.last().second },
            )
        } finally {
            compose.runOnIdle {
                desktop?.release()
                activity.get().setContent {}
                fixture.close()
            }
        }
    }

    @Config(shadows = [DesktopKeyboardTest.RecordingInputMethodManager::class])
    @Test
    fun openingTheTitleMenuInFullscreenWithKeyboardOpenFreezesResizeAndAvoidsRestart() {
        val saved = desktopCollection()
        val grid = TerminalGrid(80, 25)
        val tile = saved.tiles.first().copy(grid = grid, textSize = TileTextSize(16f, grid))
        val fixture =
            SavedWorkspaceFixture(
                saved.copy(tiles = listOf(tile)),
                preferences = SavedPreferences(extraKeys = emptyList(), keysWithoutKeyboard = true),
                native = true,
            )
        var desktop: DesktopView? = null

        fun frame(ms: Long = 40) = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        }

        fun ime(bottom: Int) = compose.runOnUiThread {
            val ime = WindowInsets.Type.ime()
            activity
                .get()
                .window
                .decorView
                .dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setInsets(ime, Insets.of(0, 0, 0, bottom))
                        .setVisible(ime, bottom > 0)
                        .build(),
                )
        }

        try {
            compose.runOnUiThread {
                val view = testDesktopView(activity.get(), fixture.owner)
                desktop = view
                activity
                    .get()
                    .setContentView(
                        FrameLayout(activity.get()).apply {
                            addView(view, FrameLayout.LayoutParams(320, 380))
                        },
                    )
                view.shown = true
                fixture.owner.foregroundEntry(deliberate = false)
                fixture.owner.resume()
            }
            compose.waitUntil(3_000) {
                frame()
                fixture.owner.controller(tile.id)?.state?.value is TerminalUiState.Live
            }
            val controller = checkNotNull(fixture.owner.controller(tile.id))
            val connection = fixture.raw.connections.single()
            runBlocking {
                withTimeout(3_000) { assertTrue(fixture.owner.fullscreen(tile.id).await()) }
            }
            settleGrid(controller) { it.frame.value?.grid != tile.grid }
            frame()
            val fullGrid = checkNotNull(controller.frame.value?.grid)

            // Open the keyboard in fullscreen and let the grid shrink above it.
            val view = checkNotNull(desktop)
            compose.runOnUiThread { view.softKeyboardRequested = true }
            ime(120)
            settleGrid(controller) {
                val shrunk = it.frame.value?.grid
                shrunk != null && shrunk.rows < fullGrid.rows
            }
            frame()
            val shrunkGrid = checkNotNull(controller.frame.value?.grid)
            val sizesBefore = compose.runOnUiThread { connection.windowSizes.size }
            val showsBefore = compose.runOnUiThread { view.glView.softKeyboardShowsForTesting() }
            DesktopKeyboardTest.RecordingInputMethodManager.calls.clear()

            fun windowFocus(focused: Boolean) = compose.runOnUiThread {
                activity.get().window.decorView.dispatchWindowFocusChanged(focused)
                ViewTreeObserver::class
                    .java
                    .getDeclaredMethod(
                        "dispatchOnWindowFocusChange",
                        Boolean::class.javaPrimitiveType,
                    )
                    .apply { isAccessible = true }
                    .invoke(view.viewTreeObserver, focused)
            }

            // Tap the fullscreen title chip to open TileMenu. On a real device the focusable popup
            // takes window focus and hides the IME while the menu is open.
            compose.runOnUiThread {
                touchView(view, MotionEvent.ACTION_DOWN, Triple(0, 40f, 12f))
                touchView(view, MotionEvent.ACTION_UP, Triple(0, 40f, 12f))
            }
            compose.onNodeWithText("Close tile").assertIsDisplayed()
            windowFocus(false)
            ime(0)
            frame(IME_DISMISS_GRACE_MILLIS + 100)

            assertEquals(
                "opening TileMenu must not trigger fullscreen resize churn",
                sizesBefore,
                compose.runOnUiThread { connection.windowSizes.size },
            )
            assertEquals(shrunkGrid, controller.frame.value?.grid)
            assertTrue(compose.runOnUiThread { view.softKeyboardRequested })
            assertEquals(
                showsBefore,
                compose.runOnUiThread { view.glView.softKeyboardShowsForTesting() },
            )
            assertEquals(
                0,
                DesktopKeyboardTest.RecordingInputMethodManager.calls.count { it == "restart" },
            )

            // Toggling Keyboard suggestions through settings while window focus is lost defers
            // restartInput until focus returns.
            runBlocking {
                withTimeout(3_000) {
                    assertTrue(
                        fixture.owner.settings
                            .update { it.copy(keyboardSuggestions = true) }
                            .await(),
                    )
                }
            }
            frame()
            assertEquals(
                "must not restartInput while window focus is lost",
                0,
                DesktopKeyboardTest.RecordingInputMethodManager.calls.count { it == "restart" },
            )

            // Returning focus keeps the fit frozen on the intermediate frame before IME insets
            // arrive (preventing a Sizing notice flash), then restores cleanly once IME returns.
            compose.runOnUiThread { view.popups.menu = null }
            compose.onNodeWithText("Close tile").assertDoesNotExist()
            windowFocus(true)
            frame()
            assertFalse(
                "focus return must hold fullscreen fit before IME insets arrive",
                controller.gridUpdate.value.pending,
            )
            assertEquals(
                "deferred compose mode must apply once window focus returns",
                1,
                DesktopKeyboardTest.RecordingInputMethodManager.calls.count { it == "restart" },
            )
            assertTrue(compose.runOnUiThread { view.glView.fullEditorForTesting() })
            ime(120)
            frame(300)
            assertEquals(sizesBefore, compose.runOnUiThread { connection.windowSizes.size })
            assertEquals(shrunkGrid, controller.frame.value?.grid)
            assertTrue(compose.runOnUiThread { view.softKeyboardRequested })

            // External window-focus loss with no app popup open also freezes the fit while away,
            // and unfreezes after the restore grace if the IME never reappears on return.
            windowFocus(false)
            ime(0)
            frame(IME_DISMISS_GRACE_MILLIS + 100)
            assertEquals(sizesBefore, compose.runOnUiThread { connection.windowSizes.size })
            assertEquals(shrunkGrid, controller.frame.value?.grid)
            windowFocus(true)
            frame()
            assertFalse(controller.gridUpdate.value.pending)
            // IME does not come back: once the restore grace expires, fullscreen expands to fit.
            frame(IME_DISMISS_GRACE_MILLIS + 100)
            settleGrid(controller) { it.frame.value?.grid == fullGrid }
            frame()
            assertEquals(fullGrid, controller.frame.value?.grid)
        } finally {
            compose.runOnIdle {
                desktop?.release()
                activity.get().setContent {}
                fixture.close()
            }
        }
    }
}
