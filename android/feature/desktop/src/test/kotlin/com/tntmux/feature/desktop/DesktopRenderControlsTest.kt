package com.tntmux.feature.desktop

import android.graphics.Insets
import android.os.Looper
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.size
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.height
import androidx.compose.ui.test.left
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.pan
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.right
import androidx.compose.ui.test.top
import androidx.compose.ui.test.up
import androidx.compose.ui.test.width
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.testing.writeOutput
import com.tntmux.core.workspace.PaneCommand
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.grid
import com.tntmux.ffi.CloseReason
import com.tntmux.terminal.gl.TerminalGlFill
import com.tntmux.terminal.gl.TerminalGlPicture
import com.tntmux.terminal.termlib.chromeForTesting
import com.tntmux.terminal.termlib.cursorForTesting
import com.tntmux.terminal.termlib.renderProbeForTesting
import com.tntmux.terminal.termlib.shownTextForTesting
import com.tntmux.terminal.termlib.terminalSnapshotIntervalNanos
import com.tntmux.terminal.termlib.votedRateForTesting
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class DesktopRenderControlsTest : DesktopComposeHostTest() {
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDesktopAsksForOneHundredTwentyHertzAndLiftsTheCapWhileTheUserInteracts() {
        // While someone touches or types, the GL desktop's surface asks for 120 Hz, and its
        // terminals' output runs past
        // the battery cap (30 fps here). One second after the last touch or key, both lapse. Tile a
        // is focused at zoom
        // 1 on an 800 by 600 desktop.
        val f =
            SavedWorkspaceFixture(
                desktopCollection(),
                preferences =
                    SavedPreferences(limitOutputFrameRate = true, keysWithoutKeyboard = false),
                native = true,
            )
        var view: DesktopView? = null
        // Whether the surface asks the display for 120 Hz, which it does exactly while someone
        // interacts (API 35+).
        fun asks() = compose.runOnUiThread { view!!.glView.votedRateForTesting == 120f }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(800, 600))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            idle(1_500)
            val probe = compose.runOnUiThread {
                f.owner
                    .controller("a")!!
                    .frame
                    .value!!
                    .panes
                    .single()
                    .engine
                    .emulator
                    .value!!
                    .renderProbeForTesting()
            }
            val display = compose.runOnUiThread {
                terminalSnapshotIntervalNanos(activity.get().window.decorView.display.refreshRate)
            }
            assertEquals("capped at rest", 33_333_333L, probe.snapshotIntervalNanos)
            assertFalse(asks())
            // A touch on a's terminal.
            touchView(view!!, android.view.MotionEvent.ACTION_DOWN, Triple(0, 90f, 150f))
            touchView(view!!, android.view.MotionEvent.ACTION_UP, Triple(0, 90f, 150f))
            idle(16)
            assertEquals("interaction is never capped", display, probe.snapshotIntervalNanos)
            assertTrue(asks())
            assertEquals(
                "the surface asks for 120 Hz (API 35+)",
                120f,
                compose.runOnUiThread { view!!.glView.votedRateForTesting },
            )
            assertEquals(1, com.tntmux.terminal.termlib.TerminalFrameRateBoost.boostedTerminals)
            idle(900)
            assertTrue("held a second", asks())
            idle(300)
            assertFalse(asks())
            assertEquals(
                "and withdraws",
                0f,
                compose.runOnUiThread { view!!.glView.votedRateForTesting },
            )
            assertEquals("output alone is capped again", 33_333_333L, probe.snapshotIntervalNanos)
            assertEquals(0, com.tntmux.terminal.termlib.TerminalFrameRateBoost.boostedTerminals)
            // A lone mark (an IME call that sends nothing) holds it and lets it go a second later
            // too.
            compose.runOnUiThread {
                com.tntmux.terminal.termlib.TerminalFrameRateBoost.markInteraction()
            }
            assertTrue(asks())
            idle(1_100)
            assertFalse(asks())
            assertEquals(0, com.tntmux.terminal.termlib.TerminalFrameRateBoost.boostedTerminals)
            // A key holds it too.
            compose.runOnUiThread {
                val editor = textEditor()!!
                editor.dispatchKeyEvent(
                    android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN,
                        android.view.KeyEvent.KEYCODE_ENTER,
                    ),
                )
                editor.dispatchKeyEvent(
                    android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_UP,
                        android.view.KeyEvent.KEYCODE_ENTER,
                    ),
                )
            }
            idle(16)
            assertTrue(asks())
            assertEquals(display, probe.snapshotIntervalNanos)
            // So does a modifier key alone, which the terminal doesn't take: the editor's key
            // listener holds it.
            idle(1_100)
            assertFalse(asks())
            compose.runOnUiThread {
                val editor = textEditor()!!
                editor.dispatchKeyEvent(
                    android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN,
                        android.view.KeyEvent.KEYCODE_SHIFT_LEFT,
                    ),
                )
                editor.dispatchKeyEvent(
                    android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_UP,
                        android.view.KeyEvent.KEYCODE_SHIFT_LEFT,
                    ),
                )
            }
            assertTrue(asks())
            // And the plain editor's IME input (wrapped as the app's own), which routes >4 KiB
            // commits through paste while refusing oversize composing text, with a text attribute
            // (API 33) too.
            val info = EditorInfo()
            val plain = compose.runOnUiThread { textEditor()!!.onCreateInputConnection(info)!! }
            assertNotEquals(
                "Keyboard suggestions off",
                0,
                info.inputType and EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
            )
            val tooLong = "x".repeat(4 * 1024 + 1)
            for ((call, make) in
                listOf<Pair<String, (android.view.inputmethod.InputConnection) -> Unit>>(
                    "commitText" to { assertTrue(it.commitText(tooLong, 1)) },
                    "commitText with an attribute" to
                        {
                            assertTrue(it.commitText(tooLong, 1, null))
                        },
                    "setComposingText" to { assertFalse(it.setComposingText(tooLong, 1)) },
                    "setComposingText with an attribute" to
                        {
                            assertFalse(it.setComposingText(tooLong, 1, null))
                        },
                    "deleteSurroundingText" to { it.deleteSurroundingText(0, 1) },
                    "sendKeyEvent" to
                        {
                            it.sendKeyEvent(
                                android.view.KeyEvent(
                                    android.view.KeyEvent.ACTION_UP,
                                    android.view.KeyEvent.KEYCODE_SHIFT_LEFT,
                                ),
                            )
                        },
                    "replaceText" to { it.replaceText(0, 0, "", 1, null) },
                )) {
                idle(1_100)
                assertFalse(call, asks())
                compose.runOnUiThread { make(plain) }
                assertTrue(call, asks())
            }
            // Released while it holds: no longer counted.
            compose.runOnUiThread { view!!.release() }
            assertEquals(0, com.tntmux.terminal.termlib.TerminalFrameRateBoost.boostedTerminals)
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aClippedGridsMarksPanItInWholeCellsAndItsCellsTakeTouchesWhereTheyShow() {
        // Tile a (focused, its text at 40 dp) runs its 80 by 24 grid past its right and bottom on
        // an 800 by 600
        // desktop. Dragging or tapping a mark pans it, as presentation only.
        val saved =
            desktopCollection().let { c ->
                c.copy(
                    tiles =
                        c.tiles.map {
                            if (it.id == "a") it.copy(textSize = TileTextSize(40f, it.grid!!))
                            else it
                        },
                )
            }
        val f = SavedWorkspaceFixture(saved, native = true)
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        fun clips() = compose.runOnUiThread {
            view!!.scene.value.tiles["a"]?.clip?.let(DesktopStrings(view!!.resources)::describe)
        }
        fun pan() = compose.runOnUiThread { view!!.holder.pan("a") }
        fun mark(edge: ClipEdge) =
            compose
                .runOnUiThread {
                    view!!.scene.value.tiles.getValue("a").marks.single { it.second == edge }.first
                }
                .let { it.left + it.width / 2f to it.top + it.height / 2f }
        fun touch(action: Int, at: Pair<Float, Float>, dx: Float = 0f, dy: Float = 0f) =
            touchView(view!!, action, Triple(0, at.first + dx, at.second + dy))
        fun tap(at: Pair<Float, Float>) {
            tap(view!!, at.first, at.second)
            frame()
        }
        try {
            compose.runOnUiThread {
                view =
                    testDesktopView(activity.get(), f.owner).apply {
                        routes = noopDesktopRoutes
                    }
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(800, 600))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            val a = f.owner.controller("a")!!
            val connection = f.raw.connections.first { it.snapshots.first().sessionId == 42uL }
            val sizes = compose.runOnUiThread { connection.windowSizes.size }
            val area = compose.runOnUiThread { view!!.scene.value.tiles.getValue("a").panes!!.area }
            assertEquals("Partly clipped: right, below", clips())
            assertTrue(area.limit.columns > 0 && area.limit.rows > 0)
            val origin = compose.runOnUiThread { view!!.terminalPanes().single() }
            // History to scroll, so a mark's drag that reached the terminal would show.
            compose.runOnUiThread {
                a.frame.value!!
                    .panes
                    .single()
                    .engine
                    .emulator
                    .value!!
                    .writeInput((1..300).joinToString("") { "\r\nline-$it" }.encodeToByteArray())
            }
            compose.waitUntil(5_000) {
                frame()
                compose.runOnUiThread {
                    view!!.tileHistoriesForTesting().values.single().maxScrollback
                } >= 250
            }
            fun back() = compose.runOnUiThread {
                view!!.tileHistoriesForTesting().values.single().scrollbackPosition
            }
            // A tap on the bottom mark: half the rows that show, down.
            tap(mark(ClipEdge.BOTTOM))
            assertEquals(GridPan(0, area.shown.rows / 2), pan())
            assertEquals("Partly clipped: above, right, below", clips())

            // Dragging the right mark left: the grid follows the finger from past the slop, whole
            // cells at a time.
            val slop = compose.runOnUiThread {
                android.view.ViewConfiguration.get(activity.get()).scaledTouchSlop.toFloat()
            }
            val right = mark(ClipEdge.RIGHT)
            touch(android.view.MotionEvent.ACTION_DOWN, right)
            touch(android.view.MotionEvent.ACTION_MOVE, right, dx = -(slop + 1f))
            frame()
            touch(
                android.view.MotionEvent.ACTION_MOVE,
                right,
                dx = -(slop + 1f + 3.5f * origin.cellWidth),
            )
            frame()
            assertEquals(
                GridPan(
                    ((1f + 3.5f * origin.cellWidth) / origin.cellWidth).toInt(),
                    area.shown.rows / 2,
                ),
                pan(),
            )
            assertEquals("Partly clipped: left, above, right, below", clips())
            val moved = compose.runOnUiThread { view!!.terminalPanes().single() }
            assertEquals(
                "its pane moved by whole cells",
                origin.left - pan().columns * origin.cellWidth,
                moved.left,
                1f,
            )
            assertEquals(origin.top - pan().rows * origin.cellHeight, moved.top, 1f)
            touch(
                android.view.MotionEvent.ACTION_UP,
                right,
                dx = -(slop + 1f + 3.5f * origin.cellWidth),
            )
            frame()
            assertEquals(3, pan().columns)
            // The bottom mark dragged up pans rows likewise; the terminal's history, which one
            // finger there would scroll, stays.
            val rows = pan().rows
            val up = mark(ClipEdge.BOTTOM)
            touch(android.view.MotionEvent.ACTION_DOWN, up)
            touch(
                android.view.MotionEvent.ACTION_MOVE,
                up,
                dy = -(slop + 1f + 2.5f * origin.cellHeight),
            )
            frame()
            touch(
                android.view.MotionEvent.ACTION_UP,
                up,
                dy = -(slop + 1f + 2.5f * origin.cellHeight),
            )
            frame()
            assertEquals(rows + 2, pan().rows)
            assertEquals(0, back())
            // Taps on the right mark reach the grid's last column, and its mark goes.
            for (i in 1..40) if (clips()!!.contains("right")) tap(mark(ClipEdge.RIGHT))
            assertEquals(area.limit.columns, pan().columns)
            assertEquals("Partly clipped: left, above, below", clips())
            // Nothing resized: the grid and its text size stay.
            assertEquals(sizes, compose.runOnUiThread { connection.windowSizes.size })
            assertEquals(TerminalGrid(80, 24), a.frame.value!!.grid)
            assertEquals(
                TileTextSize(40f, TerminalGrid(80, 24)),
                f.repo.saved.tiles.first { it.id == "a" }.textSize,
            )

            // The left mark dragged right pans back to the first column, and goes.
            val left = mark(ClipEdge.LEFT)
            touch(android.view.MotionEvent.ACTION_DOWN, left)
            touch(android.view.MotionEvent.ACTION_MOVE, left, dx = slop + 1f)
            frame()
            touch(android.view.MotionEvent.ACTION_MOVE, left, dx = 2_000f)
            touch(android.view.MotionEvent.ACTION_UP, left, dx = 2_000f)
            frame()
            assertEquals(GridPan(0, area.shown.rows / 2 + 2), pan())
            assertEquals("Partly clipped: above, right, below", clips())
            // A second finger takes a mark's drag: it stops where it was.
            val again = mark(ClipEdge.RIGHT)
            touch(android.view.MotionEvent.ACTION_DOWN, again)
            touch(
                android.view.MotionEvent.ACTION_MOVE,
                again,
                dx = -(slop + 1f + 2f * origin.cellWidth),
            )
            frame()
            val taken = pan()
            assertEquals(2, taken.columns)
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, again.first - slop - 1f - 2f * origin.cellWidth, again.second),
                Triple(1, 400f, 300f),
                index = 1,
            )
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_MOVE,
                Triple(0, again.first - 300f, again.second),
                Triple(1, 400f, 300f),
            )
            frame()
            assertEquals(taken, pan())
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_CANCEL,
                Triple(0, again.first - 300f, again.second),
                Triple(1, 400f, 300f),
            )
            frame()

            // At the last column, words from column 74 on the second row that shows: a double tap
            // on the second selects
            // it, as the panned cells take touches where they show.
            for (i in 1..40) if (clips()!!.contains("right")) tap(mark(ClipEdge.RIGHT))
            assertEquals(area.limit.columns, pan().columns)
            assertTrue(
                "no mark's tap or drag sent input",
                compose.runOnUiThread { connection.inputs.isEmpty() },
            )
            val row = pan().rows + 1
            val emulator = compose.runOnUiThread {
                a.frame.value!!.panes.single().engine.emulator.value!!
            }
            compose.runOnUiThread {
                emulator.writeInput("\u001b[${row + 1};74Hxy ab".encodeToByteArray())
            }
            // Wait for the GL thread, which takes termlib's snapshots in real time, to take the
            // screen a finger selects from.
            compose.waitUntil(2_000) {
                frame()
                compose
                    .runOnUiThread { view!!.glView.shownTextForTesting(emulator) }
                    .contains("xy ab")
            }
            val pane = compose.runOnUiThread { view!!.terminalPanes().single() }
            val word =
                pane.left + 76.5f * pane.cellWidth to pane.top + (row + 0.5f) * pane.cellHeight
            tap(word)
            idle(100)
            tap(word)
            // Its toolbar's Copy copies the word.
            compose.onNodeWithContentDescription("Copy").performClick()
            assertEquals(
                "ab",
                activity
                    .get()
                    .getSystemService(android.content.ClipboardManager::class.java)
                    .primaryClip
                    ?.getItemAt(0)
                    ?.text
                    ?.toString(),
            )
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aPanePannedOutOfViewShowsNoHistoryNotice() {
        // Tile a's window is stacked, pane 7 over rows 0 to 11 and pane 8 below, its text at 40 dp
        // showing a few rows.
        val saved =
            desktopCollection().let { c ->
                c.copy(
                    tiles =
                        c.tiles.map {
                            if (it.id == "a") it.copy(textSize = TileTextSize(40f, it.grid!!))
                            else it
                        },
                )
            }
        val f =
            SavedWorkspaceFixture(
                saved,
                native = true,
                transformSnapshot = { screen ->
                    screen.copy(
                        windows =
                            screen.windows.map { w ->
                                val pane = w.panes.single().copy(height = 12u)
                                w.copy(
                                    layoutToken = "stacked",
                                    width = 80u,
                                    height = 24u,
                                    panes = listOf(pane, pane.copy(id = 8u, y = 13u, height = 11u)),
                                )
                            },
                    )
                },
            )
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        fun controls() = compose.runOnUiThread {
            view!!.painted.tiles["a"]?.controls.orEmpty().map { it.second }
        }
        fun rows() = compose.runOnUiThread { view!!.holder.pan("a").rows }
        fun tapBottomMark() {
            val square = compose.runOnUiThread {
                view!!
                    .scene
                    .value
                    .tiles
                    .getValue("a")
                    .marks
                    .single { it.second == ClipEdge.BOTTOM }
                    .first
            }
            tap(view!!, square.left + square.width / 2f, square.top + square.height / 2f)
            frame()
        }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(800, 600))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            val a = f.owner.controller("a")!!
            // Pane 7 back in its history: its notice and Live show.
            compose.runOnUiThread {
                a.frame.value!!
                    .panes
                    .first { it.snapshot.id == 7uL }
                    .engine
                    .emulator
                    .value!!
                    .writeInput((1..100).joinToString("") { "\r\nline-$it" }.encodeToByteArray())
            }
            compose.waitUntil(5_000) {
                frame()
                compose.runOnUiThread {
                    view!!.tileHistoriesForTesting().getValue(7u).maxScrollback
                } >= 50
            }
            compose.runOnUiThread { view!!.tileHistoriesForTesting().getValue(7u).scrollBy(5) }
            compose.waitUntil(2_000) {
                frame()
                TileControl(TileAction.LIVE, 7u) in controls()
            }
            // Panned down past its last row: no notice for it, so nothing of it lies over pane 8.
            for (i in 1..20) if (rows() < 13) tapBottomMark()
            assertTrue("${rows()}", rows() >= 13)
            assertFalse(TileControl(TileAction.LIVE, 7u) in controls())
            assertEquals(
                5,
                compose.runOnUiThread {
                    view!!.tileHistoriesForTesting().getValue(7u).scrollbackPosition
                },
            )
            // A mark whose grid goes away during its drag pans nothing (a live one would pan rows
            // on as it goes up).
            val held = compose.runOnUiThread { view!!.holder.pans.getValue("a") }
            assertTrue(
                held.rows <
                    compose.runOnUiThread {
                        view!!.scene.value.tiles.getValue("a").panes!!.area.limit.rows
                    },
            )
            val square = compose.runOnUiThread {
                view!!
                    .scene
                    .value
                    .tiles
                    .getValue("a")
                    .marks
                    .single { it.second == ClipEdge.BOTTOM }
                    .first
            }
            val (x, y) = square.left + square.width / 2f to square.top + square.height / 2f
            touchView(view!!, android.view.MotionEvent.ACTION_DOWN, Triple(0, x, y))
            compose.runOnUiThread {
                f.raw.listeners[
                        f.raw.connections.indexOfLast { it.snapshots.first().sessionId == 42uL }]
                    .onClosed(CloseReason.DETACHED)
            }
            compose.waitUntil(2_000) {
                frame()
                a.state.value is TerminalUiState.Closed
            }
            touchView(view!!, android.view.MotionEvent.ACTION_MOVE, Triple(0, x, y - 100f))
            touchView(view!!, android.view.MotionEvent.ACTION_MOVE, Triple(0, x, y - 200f))
            touchView(view!!, android.view.MotionEvent.ACTION_UP, Triple(0, x, y - 200f))
            frame()
            assertEquals(held, compose.runOnUiThread { view!!.holder.pans["a"] })
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDesktopFollowsTheCursorWhileTyping() {
        // Once a key typed into the focused tile moves its cursor out of view, the view follows it.
        // Tile a (focused,
        // its text at 40 dp, so its 80 by 24 grid is cut at the tile's right and bottom) and b (its
        // grid fitted), on a
        // 400 by 302 desktop.
        val saved =
            desktopCollection().let { c ->
                c.copy(
                    tiles =
                        c.tiles.map {
                            if (it.id == "a") it.copy(textSize = TileTextSize(40f, it.grid!!))
                            else it
                        },
                )
            }
        val f = SavedWorkspaceFixture(saved, native = true)
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        fun camera() = f.repo.saved.viewport!!
        fun pan() = compose.runOnUiThread { view!!.holder.pan("a") }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            fun output(id: String, text: String) {
                runBlocking {
                    f.owner
                        .controller(id)!!
                        .frame
                        .value!!
                        .panes
                        .single()
                        .engine
                        .writeOutput(text.toByteArray())
                }
                repeat(3) { frame() }
            }
            // Where its emulator shows the cursor, once its output is in.
            fun settled(id: String, cursor: Pair<Int, Int>?) =
                compose.waitUntil(2_000) {
                    frame()
                    compose.runOnUiThread {
                        f.owner
                            .controller(id)!!
                            .frame
                            .value!!
                            .panes
                            .single()
                            .engine
                            .emulator
                            .value!!
                            .cursorForTesting()
                    } == cursor
                }
            // A key from the hardware keyboard, into the pane taking keys.
            fun type() {
                compose.runOnUiThread {
                    val editor = textEditor()!!
                    for (action in
                        listOf(
                            android.view.KeyEvent.ACTION_DOWN,
                            android.view.KeyEvent.ACTION_UP,
                        )) editor.dispatchKeyEvent(
                        android.view.KeyEvent(action, android.view.KeyEvent.KEYCODE_DPAD_RIGHT),
                    )
                }
                frame()
            }
            fun shown() = compose.runOnUiThread { view!!.scene.value.layout!!.camera }
            // Output alone moves nothing, a query's reply included: the cursor at the grid's last
            // cell stays cut off.
            output("a", "\u001b[6n\u001b[24;80H")
            settled("a", 23 to 79)
            assertEquals(GridPan.NONE, pan())
            // After a key (the cursor still showing), its echo moving the cursor out of view pans
            // the grid to it.
            output("a", "\u001b[H")
            settled("a", 0 to 0)
            type()
            assertEquals(GridPan.NONE, pan())
            // A new key after an idle window renews following before any queued layout runs.
            compose.runOnUiThread {
                org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(2_100))
                view!!.glView.onTyped()
            }
            output("a", "\u001b[24;80H")
            compose.waitUntil(2_000) {
                frame()
                pan() != GridPan.NONE
            }
            val area = compose.runOnUiThread { view!!.scene.value.tiles.getValue("a").panes!!.area }
            pan().let { pan ->
                assertTrue("$pan $area", 79 in pan.columns until pan.columns + area.shown.columns)
                assertTrue("$pan $area", 23 in pan.rows until pan.rows + area.shown.rows)
            }
            assertEquals(DesktopViewport(), camera())
            // CR/LF at the last screen row scrolls without increasing its row number.
            output("a", "\r\n")
            settled("a", 23 to 0)
            compose.waitUntil(2_000) {
                frame()
                pan().columns == 0
            }
            output("a", "\u001b[24;80H")
            settled("a", 23 to 79)
            compose.waitUntil(2_000) {
                frame()
                pan().columns > 0
            }
            // A tap on its left mark is the user's: the grid stays where that put it as the cursor
            // moves on, out of view.
            val left = compose.runOnUiThread {
                view!!
                    .scene
                    .value
                    .tiles
                    .getValue("a")
                    .marks
                    .single { it.second == ClipEdge.LEFT }
                    .first
            }
            tap(view!!, left.left + left.width / 2f, left.top + left.height / 2f)
            frame()
            val tapped = pan()
            assertTrue("$tapped", 78 !in tapped.columns until tapped.columns + area.shown.columns)
            output("a", "\u001b[24;79H")
            settled("a", 23 to 78)
            frame()
            assertEquals(tapped, pan())
            // b, lower on the desktop at zoom 2, its last rows below it: the camera moves to its
            // cursor, centring it, and is saved.
            runBlocking {
                assertTrue(f.owner.focus("b").await())
                assertTrue(f.owner.setViewport(DesktopViewport(220f, -100f, 2f)).await())
            }
            output("b", "\u001b[H")
            settled("b", 0 to 0)
            type()
            assertEquals(DesktopViewport(220f, -100f, 2f), camera())
            output("b", "\u001b[24;1H")
            compose.waitUntil(2_000) {
                frame()
                camera().y > -100f && camera() == shown()
            }
            assertEquals(220f, camera().x, 0f)
            assertEquals(2f, camera().zoom, 0f)
            // Output that leaves the cursor where it was moves nothing.
            val followed = camera()
            output("b", "x\b")
            settled("b", 23 to 0)
            frame()
            assertEquals(followed, camera())
            // Two moves in a row (down and left, then right): the second shows at once, from the
            // first, while the first is
            // still being saved, and is the one that stays. (Once the last step's two seconds are
            // over, as each step
            // that sets the camera itself waits.)
            idle(2_100)
            output("b", "\u001b[1;41H")
            runBlocking {
                assertTrue(f.owner.setViewport(DesktopViewport(280f, 0f, 3f)).await())
            }
            settled("b", 0 to 40)
            type()
            assertEquals(DesktopViewport(280f, 0f, 3f), camera())
            compose.runOnUiThread {
                f.repo.gateOnWrite = f.repo.writes + 1
                f.repo.writeGate = CompletableDeferred()
            }
            // (Each once its screen reaches the view, from the emulator's thread.)
            output("b", "\u001b[24;1H")
            settled("b", 23 to 0)
            compose.waitUntil(2_000) {
                frame()
                shown().let { it.x < 280f && it.y > 0f }
            }
            val first = shown()
            assertEquals(
                "line return aligns the tile left without desktop beside it",
                220f,
                first.x,
                0f,
            )
            output("b", "\u001b[24;80H")
            settled("b", 23 to 79)
            compose.waitUntil(2_000) {
                frame()
                shown().x > first.x
            }
            val second = shown()
            assertEquals(DesktopViewport(280f, 0f, 3f), camera())
            compose.runOnUiThread { f.repo.writeGate!!.complete(Unit) }
            compose.waitUntil(2_000) {
                frame()
                camera() == second
            }
            // Not while its program hides the cursor, nor while its view is back in history (as the
            // extra keys leave it), nor in fullscreen, nor once the key is long past (each step
            // typing with the cursor home, in view, once the last step's two seconds are over).
            idle(2_100)
            output("b", "\u001b[H")
            runBlocking {
                assertTrue(f.owner.setViewport(DesktopViewport(220f, -100f, 2f)).await())
            }
            settled("b", 0 to 0)
            type()
            output("b", "\u001b[?25l\u001b[24;1H")
            settled("b", null)
            frame()
            assertEquals(DesktopViewport(220f, -100f, 2f), camera())
            output("b", "\u001b[?25h" + "\r\n".repeat(30) + "\u001b[H")
            settled("b", 0 to 0)
            type()
            compose.runOnUiThread { view!!.tileHistoriesForTesting().values.single().scrollBy(5) }
            output("b", "\u001b[24;1H")
            settled("b", 23 to 0)
            frame()
            assertEquals(DesktopViewport(220f, -100f, 2f), camera())
            idle(2_100)
            compose.runOnUiThread {
                view!!.tileHistoriesForTesting().values.single().scrollToBottom()
            }
            frame()
            assertEquals(DesktopViewport(220f, -100f, 2f), camera())
            runBlocking { assertTrue(f.owner.fullscreen("b").await()) }
            frame()
            // (Each waits out its fullscreen fit, b's and a's as its swipe neighbour, as a slow run
            // would: each installs a
            // fresh screen at its fit.)
            for (id in listOf("a", "b")) settleGrid(f.owner.controller(id)!!) { true }
            output("b", "\u001b[H")
            settled("b", 0 to 0)
            type()
            output("b", "\u001b[24;1H")
            settled("b", 23 to 0)
            frame()
            assertEquals(DesktopViewport(220f, -100f, 2f), camera())
            output("b", "\u001b[H")
            runBlocking { assertTrue(f.owner.fullscreen(null).await()) }
            idle(2_100)
            output("b", "\u001b[24;1H")
            settled("b", 23 to 0)
            frame()
            assertEquals(DesktopViewport(220f, -100f, 2f), camera())
            // A pan of the user's within the two seconds stands, and a key typed while its finger
            // is down starts no follow:
            // the cursor moving on doesn't bring the camera back.
            output("b", "\u001b[H")
            settled("b", 0 to 0)
            type()
            // (A finger from the empty desktop above b, held still before it lifts: no fling.)
            touchView(view!!, android.view.MotionEvent.ACTION_DOWN, Triple(0, 200f, 50f))
            frame()
            touchView(view!!, android.view.MotionEvent.ACTION_MOVE, Triple(0, 150f, 50f))
            frame()
            touchView(view!!, android.view.MotionEvent.ACTION_MOVE, Triple(0, 100f, 50f))
            type()
            idle(200)
            touchView(view!!, android.view.MotionEvent.ACTION_MOVE, Triple(0, 100f, 50f))
            touchView(view!!, android.view.MotionEvent.ACTION_UP, Triple(0, 100f, 50f))
            compose.waitUntil(2_000) {
                frame()
                camera().x > 220f
            }
            val panned = camera()
            output("b", "\u001b[24;1H")
            settled("b", 23 to 0)
            frame()
            assertEquals(panned, camera())
            // Nor once focus is cleared just after a key.
            idle(2_100)
            output("b", "\u001b[H")
            runBlocking {
                assertTrue(f.owner.setViewport(DesktopViewport(220f, -100f, 2f)).await())
            }
            settled("b", 0 to 0)
            type()
            runBlocking { assertTrue(f.owner.clearFocus().await()) }
            frame()
            val unfocusedCamera = camera()
            compose.runOnUiThread {
                view!!.glView.onTyped()
            } // Late input callback after focus changed.
            frame()
            assertEquals(unfocusedCamera, camera())
            output("b", "\u001b[24;1H")
            settled("b", 23 to 0)
            frame()
            assertEquals(DesktopViewport(220f, -100f, 2f), camera())
            // Only the pane typed into: a, focused just after a key typed into b, stays where it
            // was, though its cursor
            // (at its grid's last cell) is below the desktop.
            output("b", "\u001b[H")
            settled("b", 0 to 0)
            runBlocking {
                assertTrue(f.owner.focus("b").await())
                assertTrue(f.owner.setViewport(DesktopViewport(150f, -100f, 2f)).await())
            }
            frame()
            type()
            runBlocking { assertTrue(f.owner.focus("a").await()) }
            // (Its fullscreen fit and the size back after it gave it fresh screens: its cursor goes
            // back to the cell.)
            output("a", "\u001b[24;79H")
            settled("a", 23 to 78)
            repeat(3) { frame() }
            assertEquals(DesktopViewport(150f, -100f, 2f), camera())
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDesktopsMarksClippedTilesAndGridsAndFrameRates() {
        // The desktop's clipping chevrons and frame-rate marks. Tile a is focused, with its text at
        // 40 dp, so its 80 by
        // 24 grid runs past the tile's right and bottom. Tiles a and b are at zoom 1 on an 800 by
        // 600 desktop.
        val saved =
            desktopCollection().let { c ->
                c.copy(
                    tiles =
                        c.tiles.map {
                            if (it.id == "a") it.copy(textSize = TileTextSize(40f, it.grid!!))
                            else it
                        },
                )
            }
        // (A second tmux window, for a switch.)
        val f =
            SavedWorkspaceFixture(
                saved,
                native = true,
                transformSnapshot = { screen ->
                    screen.copy(
                        windows =
                            screen.windows +
                                screen.windows
                                    .single()
                                    .copy(
                                        id = 92u,
                                        name = "",
                                        active = false,
                                        panes =
                                            screen.windows.single().panes.map {
                                                it.copy(id = 109u)
                                            },
                                    ),
                    )
                },
            )
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        // How each tile's content clips its grid, by tile, and how the desktop's edges clip the
        // focused tile, under the key `focused`.
        fun clips() = compose.runOnUiThread {
            val scene = view!!.scene.value
            val strings = DesktopStrings(view!!.resources)
            scene.tiles
                .mapNotNull { (id, tile) -> tile.clip?.let { id to strings.describe(it) } }
                .toMap() +
                listOfNotNull(scene.focusedClip?.let { "focused" to strings.describe(it) })
        }
        // Each tile's frame-rate label, as drawn.
        fun rates() = compose.runOnUiThread {
            view!!
                .painted
                .tiles
                .mapNotNull { (id, tile) -> tile.rate?.let { id to it.first } }
                .toMap()
        }
        fun fills(color: Int) =
            compose
                .runOnUiThread { view!!.glView.chromeForTesting().layers.flatMap { it.over } }
                .filterIsInstance<TerminalGlFill>()
                .filter { it.color == color }
        fun camera(x: Float) {
            runBlocking {
                assertTrue(f.owner.setViewport(DesktopViewport(x, 0f, 1f)).await())
            }
            frame()
        }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(800, 600))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            // a's grid is cut at its right and bottom, b's isn't.
            assertEquals("Partly clipped: right, below", clips()["a"])
            assertNull(clips()["b"])
            fun marks(id: String) = compose.runOnUiThread {
                view!!.scene.value.tiles[id]?.marks.orEmpty().size
            }
            assertEquals(2, marks("a"))
            // The focused tile cut by the desktop's left edge, then off it: chevrons above every
            // tile; none once back.
            camera(100f)
            assertEquals("Partly clipped: left", clips()["focused"])
            assertEquals(
                1,
                compose.runOnUiThread {
                    view!!.glView.chromeForTesting().layers.single { it.layer == 1.5f }.under.size
                },
            )
            // Not while a camera gesture moves the desktop (a finger panning from the empty
            // desktop).
            touchView(view!!, android.view.MotionEvent.ACTION_DOWN, Triple(0, 700f, 500f))
            touchView(view!!, android.view.MotionEvent.ACTION_MOVE, Triple(0, 650f, 500f))
            frame()
            assertNull(clips()["focused"])
            touchView(view!!, android.view.MotionEvent.ACTION_CANCEL, Triple(0, 650f, 500f))
            frame()
            camera(100f)
            camera(400f)
            assertEquals("Off-screen: left", clips()["focused"])
            camera(0f)
            assertNull(clips()["focused"])
            // With Settings › Developer's outlines on, each tile's mark: green and "full" at the
            // full rate, amber with its
            // rate when slowed (b, all but its last 10 px off the desktop's left); off again, none.
            assertTrue(rates().isEmpty())
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(showFrameRateClasses = true) }.await())
            }
            frame()
            assertEquals(mapOf("a" to "full", "b" to "full"), rates())
            assertEquals(8, fills(DesktopColors.RATE_FULL).size)
            camera(390f)
            assertEquals("10 fps", rates()["b"])
            assertEquals(4, fills(DesktopColors.RATE_REDUCED).size)
            runBlocking {
                assertTrue(
                    f.owner.settings.update { it.copy(showFrameRateClasses = false) }.await(),
                )
            }
            frame()
            assertTrue(rates().isEmpty())
            // While a's window switches (its save held), its chip's spinner turns: the desktop
            // draws each frame anew.
            camera(0f)
            fun chip() = compose.runOnUiThread {
                view!!
                    .glView
                    .chromeForTesting()
                    .layers
                    .single { it.layer == 0f }
                    .under
                    .filterIsInstance<TerminalGlPicture>()
                    .first()
                    .image
            }
            compose.runOnUiThread {
                f.repo.gateOnWrite = f.repo.writes + 1
                f.repo.writeGate = CompletableDeferred()
            }
            val switched = f.owner.switchWindow("a", 92u)
            compose.waitUntil(2_000) {
                frame()
                f.owner.controller("a")!!.windowSwitch.value.pending
            }
            val turning = chip()
            compose.runOnUiThread { assertTrue(view!!.scene.value.spinning) }
            idle(300)
            assertNotEquals(turning, chip())
            compose.runOnUiThread { f.repo.writeGate!!.complete(Unit) }
            compose.waitUntil(2_000) {
                frame()
                switched.isCompleted && !f.owner.controller("a")!!.windowSwitch.value.pending
            }
            // Then it stops turning: once the switch settles, the desktop draws no more frames,
            // each
            // of which would publish a new scene.
            frame()
            compose.runOnUiThread { assertFalse(view!!.scene.value.spinning) }
            idle(500)
            val settled = compose.runOnUiThread { view!!.scene.value }
            idle(300)
            assertSame(settled, compose.runOnUiThread { view!!.scene.value })
            // Unfocused, a's grid keeps its cut but has no marks to pan it (they'd catch a pan).
            runBlocking { assertTrue(f.owner.focus("b").await()) }
            frame()
            assertEquals("Partly clipped: right, below", clips()["a"])
            assertEquals(0, marks("a"))
            runBlocking { assertTrue(f.owner.focus("a").await()) }
            frame()
            assertEquals(2, marks("a"))
            // No chevrons in fullscreen, even while a swipe drags its strip.
            runBlocking { assertTrue(f.owner.fullscreen("a").await()) }
            frame()
            assertNull(clips()["focused"])
            touchView(view!!, android.view.MotionEvent.ACTION_DOWN, Triple(0, 300f, 10f))
            touchView(view!!, android.view.MotionEvent.ACTION_MOVE, Triple(0, 250f, 10f))
            touchView(view!!, android.view.MotionEvent.ACTION_MOVE, Triple(0, 150f, 10f))
            frame()
            assertNull(clips()["focused"])
            touchView(view!!, android.view.MotionEvent.ACTION_CANCEL, Triple(0, 150f, 10f))
            frame()
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun openingTheKeyboardRevealsTheCursorTransientlyWithoutPersistingViewport() {
        val saved =
            desktopCollection().let { c ->
                c.copy(
                    viewport = DesktopViewport(),
                    focusedTileId = "b",
                    tiles =
                        c.tiles.map {
                            when (it.id) {
                                "a" ->
                                    it.copy(
                                        grid = TerminalGrid(80, 24),
                                        textSize = TileTextSize(24f, TerminalGrid(80, 24)),
                                    )
                                "b" -> it.copy(grid = TerminalGrid(80, 24))
                                else -> it
                            }
                        },
                )
            }
        val f =
            SavedWorkspaceFixture(
                saved,
                preferences = SavedPreferences(extraKeys = emptyList(), keysWithoutKeyboard = true),
                native = true,
            )
        var view: DesktopView? = null
        var heldResize: CompletableDeferred<Unit>? = null

        fun frame(ms: Long = 20) = compose.runOnUiThread {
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

        fun output(id: String, text: String) {
            runBlocking {
                f.owner
                    .controller(id)!!
                    .frame
                    .value!!
                    .panes
                    .single()
                    .engine
                    .writeOutput(text.toByteArray())
            }
            repeat(3) { frame() }
        }

        fun settled(id: String, cursor: Pair<Int, Int>?) =
            compose.waitUntil(2_000) {
                frame()
                compose.runOnUiThread {
                    f.owner
                        .controller(id)!!
                        .frame
                        .value!!
                        .panes
                        .single()
                        .engine
                        .emulator
                        .value!!
                        .cursorForTesting()
                } == cursor
            }

        fun savedCamera() = f.repo.saved.viewport!!

        fun shownCamera() = compose.runOnUiThread { view!!.scene.value.layout!!.camera }

        fun panOf(id: String) = compose.runOnUiThread { view!!.holder.pan(id) }

        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            // Position tile b so its bottom row is visible at height=302, then covered once a
            // 140 px keyboard opens.
            val baseCamera = DesktopViewport(220f, 10f, 2f)
            runBlocking { assertTrue(f.owner.setViewport(baseCamera).await()) }
            output("b", "\u001b[24;1H")
            settled("b", 23 to 0)
            frame()
            val writesBefore = f.repo.writes
            compose.runOnUiThread { view!!.softKeyboardRequested = true }
            // Animate IME across multiple steps: camera shifts transiently with zero DataStore
            // writes.
            for (bottom in listOf(60, 100, 140)) {
                ime(bottom)
                repeat(3) { frame() }
            }
            val shifted = shownCamera()
            assertTrue(
                "opening keyboard must shift camera to keep cursor visible: base=$baseCamera shown=$shifted",
                shifted.y > baseCamera.y,
            )
            assertEquals("keyboard reveal must not write to DataStore", writesBefore, f.repo.writes)
            assertEquals(baseCamera, savedCamera())

            // Shrinking the keyboard relaxes the camera back toward baseCamera, and shrinking far
            // enough for the cursor to fit clears the shift completely.
            ime(60)
            repeat(3) { frame() }
            assertTrue(shownCamera().y < shifted.y)
            assertEquals(writesBefore, f.repo.writes)
            output("b", "\u001b[1;1H")
            settled("b", 0 to 0)
            ime(40)
            repeat(3) { frame() }
            assertEquals(baseCamera, shownCamera())

            // Typing while the keyboard is open shifts transiently without persisting to DataStore,
            // and closing the keyboard restores baseCamera.
            ime(140)
            repeat(3) { frame() }
            compose.runOnUiThread { view!!.glView.onTyped() }
            output("b", "\u001b[24;1H")
            settled("b", 23 to 0)
            repeat(3) { frame() }
            assertTrue(shownCamera().y > baseCamera.y)
            assertEquals(writesBefore, f.repo.writes)

            // Closing the keyboard restores baseCamera cleanly.
            compose.runOnUiThread { view!!.softKeyboardRequested = false }
            ime(0)
            repeat(3) { frame() }
            assertEquals(baseCamera, shownCamera())
            assertEquals(writesBefore, f.repo.writes)

            // Manual pan while the keyboard is open starts smoothly from the shifted camera, is
            // preserved when the keyboard later closes, and further IME resizes do not fight it.
            compose.runOnUiThread { view!!.softKeyboardRequested = true }
            ime(140)
            repeat(3) { frame() }
            val shiftedBeforePan = shownCamera()
            assertTrue(shiftedBeforePan.y > baseCamera.y)
            touchView(view!!, MotionEvent.ACTION_DOWN, Triple(0, 385f, 80f))
            touchView(view!!, MotionEvent.ACTION_MOVE, Triple(0, 330f, 80f))
            touchView(view!!, MotionEvent.ACTION_UP, Triple(0, 330f, 80f))
            compose.waitUntil(2_000) {
                frame()
                savedCamera() != baseCamera
            }
            val manualCamera = savedCamera()
            assertEquals(shiftedBeforePan.y, manualCamera.y, 0.5f)
            ime(120)
            repeat(3) { frame() }
            assertEquals(manualCamera, shownCamera())
            compose.runOnUiThread { view!!.softKeyboardRequested = false }
            ime(0)
            repeat(3) { frame() }
            assertEquals(manualCamera, shownCamera())

            // Desktop mode with a clipped grid (tile a): stage 1 GridPan reveals the cursor inside
            // the clipped grid before shifting the camera.
            runBlocking {
                assertTrue(f.owner.setViewport(DesktopViewport()).await())
                assertTrue(f.owner.focus("a").await())
            }
            output("a", "\u001b[24;80H")
            settled("a", 23 to 79)
            frame()
            compose.runOnUiThread { view!!.softKeyboardRequested = true }
            ime(100)
            repeat(3) { frame() }
            assertTrue(
                "clipped desktop tile must pan grid to reveal cursor on keyboard open",
                panOf("a").rows > 0 || panOf("a").columns > 0,
            )
            // Switching focus to tile b while the keyboard is already open reveals b's cursor too.
            runBlocking {
                assertTrue(f.owner.setViewport(baseCamera).await())
                assertTrue(f.owner.focus("b").await())
            }
            output("b", "\u001b[24;1H")
            settled("b", 23 to 0)
            repeat(3) { frame() }
            assertTrue(shownCamera().y > baseCamera.y)
            // Switching from a shifted tile to an off-screen or hidden-cursor tile while the
            // keyboard stays open clears the stale transient shift back to baseCamera.
            runBlocking { assertTrue(f.owner.focus("a").await()) }
            repeat(3) { frame() }
            assertEquals(baseCamera, shownCamera())
            output("a", "\u001b[?25l")
            settled("a", null)
            runBlocking { assertTrue(f.owner.focus("b").await()) }
            repeat(3) { frame() }
            assertTrue(shownCamera().y > baseCamera.y)
            runBlocking { assertTrue(f.owner.focus("a").await()) }
            repeat(3) { frame() }
            assertEquals(baseCamera, shownCamera())
            output("a", "\u001b[?25h")
            settled("a", 23 to 79)
            runBlocking { assertTrue(f.owner.focus("b").await()) }
            repeat(3) { frame() }
            // Generic hidden cursor without a structured input box does not pan.
            compose.runOnUiThread { view!!.softKeyboardRequested = false }
            ime(0)
            repeat(3) { frame() }
            output("b", "\u001b[?25l\u001b[24;1H")
            settled("b", null)
            compose.runOnUiThread { view!!.softKeyboardRequested = true }
            ime(140)
            repeat(3) { frame() }
            assertEquals(baseCamera, shownCamera())
            output("b", "\u001b[?25h")
            settled("b", 23 to 0)
            compose.runOnUiThread { view!!.softKeyboardRequested = false }
            ime(0)
            repeat(3) { frame() }

            // Scrollback guard: scrolled-back history does not pan when opening the keyboard.
            val bController = f.owner.controller("b")!!
            val bPane = (bController.state.value as TerminalUiState.Live).paneId
            runBlocking { assertTrue(f.owner.setViewport(baseCamera).await()) }
            output("b", "\r\n".repeat(30) + "\u001b[24;5H")
            settled("b", 23 to 4)
            compose.waitUntil(2_000) {
                frame()
                compose.runOnUiThread {
                    view!!.tileHistoriesForTesting().getValue(bPane).maxScrollback > 0
                }
            }
            compose.runOnUiThread {
                val history = view!!.tileHistoriesForTesting().getValue(bPane)
                history.scrollBy(5)
                assertTrue(history.scrollbackPosition > 0)
            }
            compose.runOnUiThread { view!!.softKeyboardRequested = true }
            ime(140)
            repeat(3) { frame() }
            assertEquals(baseCamera, shownCamera())
            compose.runOnUiThread {
                view!!.tileHistoriesForTesting().getValue(bPane).scrollToBottom()
                view!!.softKeyboardRequested = false
            }
            ime(0)
            repeat(3) { frame() }

            // Wholly off-screen focused tile is left to Locate rather than auto-panned.
            val farAway = DesktopViewport(-500f, -500f, 2f)
            runBlocking { assertTrue(f.owner.setViewport(farAway).await()) }
            frame()
            compose.runOnUiThread { view!!.softKeyboardRequested = true }
            ime(140)
            repeat(3) { frame() }
            assertEquals(farAway, shownCamera())
            compose.runOnUiThread { view!!.softKeyboardRequested = false }
            ime(0)
            repeat(3) { frame() }

            // Claude Code hides the hardware cursor (`\e[?25l`) inside a confirmed
            // `ProgramInput.Line` prompt box: opening the keyboard still reveals the prompt box.
            val bSessionId = saved.tiles.first { it.id == "b" }.sessionId
            val bConnIndex =
                f.raw.connections.indexOfLast { it.snapshots.first().sessionId == bSessionId }
            val bListener = f.raw.listeners[bConnIndex]
            var bSeq = f.raw.connections[bConnIndex].snapshots.last().watermark
            fun reportCommand(command: String) = compose.runOnUiThread {
                bSeq += 1u
                bListener.onPaneCommand(bSeq, bPane, PaneCommand(command, false, null))
            }
            runBlocking { assertTrue(f.owner.setViewport(baseCamera).await()) }
            reportCommand("claude")
            val rule = "─".repeat(80)
            output(
                "b",
                "\u001b[2J\u001b[21;1H$rule\u001b[22;1H❯\u00a0hello\u001b[23;1H$rule\u001b[22;8H\u001b[?25l",
            )
            settled("b", null)
            frame()
            compose.runOnUiThread { view!!.softKeyboardRequested = true }
            ime(140)
            repeat(3) { frame() }
            assertTrue(
                "hidden-cursor Claude Code input box must still be revealed",
                shownCamera().y > baseCamera.y,
            )
            // Typing in hidden-cursor Claude Code also wakes watchFollow and follows cursor moves.
            compose.runOnUiThread { view!!.softKeyboardRequested = false }
            ime(0)
            repeat(3) { frame() }
            output(
                "b",
                "\u001b[2J\u001b[1;1H$rule\u001b[2;1H❯\u00a0hi\u001b[3;1H$rule\u001b[2;5H\u001b[?25l",
            )
            compose.waitUntil(2_000) {
                frame()
                compose.runOnUiThread {
                    val emulator = bController.frame.value!!.panes.single().engine.emulator.value!!
                    view!!.glView.shownTextForTesting(emulator).contains("❯\u00a0hi")
                }
            }
            compose.runOnUiThread { view!!.softKeyboardRequested = true }
            ime(140)
            repeat(3) { frame() }
            assertEquals(baseCamera, shownCamera())
            compose.runOnUiThread { view!!.glView.onTyped() }
            output(
                "b",
                "\u001b[2J\u001b[21;1H$rule\u001b[22;1H❯\u00a0hello\u001b[23;1H$rule\u001b[22;8H\u001b[?25l",
            )
            compose.waitUntil(2_000) {
                frame()
                shownCamera().y > baseCamera.y
            }
            compose.runOnUiThread { view!!.softKeyboardRequested = false }
            ime(0)
            repeat(3) { frame() }
            assertEquals(baseCamera, shownCamera())

            // Fullscreen mode: while tmux's 250 ms resize is still pending, Stage 1 GridPan
            // immediately reveals bottom rows above the keyboard, then resets once resized; exiting
            // fullscreen while the keyboard stays open reveals the desktop cursor again.
            reportCommand("bash")
            runBlocking { assertTrue(f.owner.fullscreen("b").await()) }
            for (id in listOf("a", "b")) settleGrid(f.owner.controller(id)!!) { true }
            val fullRows = f.owner.controller("b")!!.frame.value!!.grid.rows
            output("b", "\u001b[?25h\u001b[${fullRows};1H")
            settled("b", (fullRows - 1) to 0)
            val gate = CompletableDeferred<Unit>()
            heldResize = gate
            compose.runOnUiThread {
                f.raw.connections.forEach { it.sizeGate = gate }
                view!!.softKeyboardRequested = true
            }
            ime(120)
            repeat(3) { frame() }
            assertTrue(
                "fullscreen must pan clipped grid before 250 ms resize lands",
                panOf("b").rows > 0,
            )
            gate.complete(Unit)
            settleGrid(f.owner.controller("b")!!) {
                it.frame.value!!.grid.rows < fullRows
            }
            frame()
            assertEquals(GridPan.NONE, panOf("b"))

            // Exiting fullscreen while the keyboard stays open reveals tile b's desktop cursor
            // without waiting for a new keystroke or persisting the camera.
            val exitBase = DesktopViewport(220f, -60f, 2f)
            runBlocking { assertTrue(f.owner.setViewport(exitBase).await()) }
            val smallRows = f.owner.controller("b")!!.frame.value!!.grid.rows
            output("b", "\u001b[${smallRows};1H")
            settled("b", (smallRows - 1) to 0)
            runBlocking { assertTrue(f.owner.fullscreen(null).await()) }
            repeat(3) { frame() }
            assertTrue(
                "exiting fullscreen while keyboard stays open must reveal desktop cursor",
                shownCamera().y > exitBase.y,
            )
            assertEquals(exitBase, savedCamera())
        } finally {
            compose.runOnIdle {
                heldResize?.complete(Unit)
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }
}
