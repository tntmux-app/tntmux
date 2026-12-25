package com.tntmux.feature.desktop

import android.os.Looper
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.height
import androidx.compose.ui.test.left
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.right
import androidx.compose.ui.test.top
import androidx.compose.ui.test.width
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.testing.host
import com.tntmux.core.workspace.OutputVisibility
import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.grid
import com.tntmux.ffi.MouseMode
import com.tntmux.ffi.MouseTracking
import com.tntmux.terminal.gl.TerminalGlChromeLayer
import com.tntmux.terminal.gl.TerminalGlFill
import com.tntmux.terminal.gl.TerminalGlPicture
import com.tntmux.terminal.termlib.chromeForTesting
import com.tntmux.terminal.termlib.hyperlinksForTesting
import com.tntmux.terminal.termlib.placementsForTesting
import com.tntmux.terminal.termlib.shownTextForTesting
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.connectbot.terminal.ScrollController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class DesktopOutputPresentationTest : DesktopComposeHostTest() {
    @Test
    fun theDesktopDrawsThePageOnTheGlSurfaceAndPresentsWhatShows() {
        // The desktop as Views on one GL surface. Two tiles 220 dp apart at zoom 1, a focused.
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        fun connection(id: String) =
            f.raw.connections.first {
                it.snapshots.first().sessionId == (if (id == "a") 42uL else 43uL)
            }
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }
        var view: DesktopView? = null
        val host = android.widget.FrameLayout(activity.get())
        fun size(width: Int) = compose.runOnUiThread {
            view!!.layoutParams = android.widget.FrameLayout.LayoutParams(width, 302)
            shadowOf(Looper.getMainLooper()).idle()
        }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                host.addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                activity.get().setContentView(host)
                view!!.shown = true
            }
            frame()
            compose.runOnUiThread {
                val first = view!!.glView.chromeForTesting()
                assertEquals("before the workspace loads, its status", 1, first.layers.size)
                assertEquals(
                    TerminalGlFill(0, 0, 400, 302, DesktopPalette.LIGHT.surface),
                    first.layers.single().under.first(),
                )
                f.owner.foregroundEntry(deliberate = false)
            }
            frame()
            compose.runOnUiThread {
                // Loaded, not yet connected: the tiles' chrome, without a terminal area.
                assertTrue(view!!.shown)
                val offline = view!!.glView.chromeForTesting().layers
                assertEquals(listOf(0f, 1f), offline.map { it.layer })
                assertTrue(
                    offline.none { layer ->
                        layer.under.any { it is TerminalGlFill && it.color == DesktopColors.BLACK }
                    },
                )
                assertEquals(emptyList<List<Float>>(), view!!.glView.placementsForTesting())
                // Fullscreen with no connection yet: its tile alone, nothing to present.
                runBlocking { assertTrue(f.owner.fullscreen("a").await()) }
            }
            frame()
            compose.runOnUiThread {
                assertEquals(
                    listOf(0f),
                    view!!.glView.chromeForTesting().layers.map { it.layer },
                )
                runBlocking { assertTrue(f.owner.fullscreen(null).await()) }
            }
            frame()
            compose.runOnUiThread { f.owner.resume() }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            compose.runOnUiThread {
                val chrome = view!!.glView.chromeForTesting()
                assertEquals(DesktopColors.BACKGROUND, chrome.background)
                assertEquals(
                    "a layer a tile, in order",
                    listOf(0f, 1f),
                    chrome.layers.map { it.layer },
                )
                // Fullscreen raised a above b: each tile's layer by where its surface lies.
                val a = chrome.layers.first { (it.under.first() as TerminalGlFill).left == 0 }
                val b = chrome.layers.first { (it.under.first() as TerminalGlFill).left == 220 }
                assertEquals(listOf(1f, 0f), listOf(a.layer, b.layer))
                assertEquals(
                    "its surface, then its bar, focused",
                    listOf(
                        TerminalGlFill(0, 0, 180, 240, DesktopPalette.LIGHT.surface),
                        TerminalGlFill(0, 0, 180, 32, DesktopPalette.LIGHT.primaryContainer),
                    ),
                    a.under.take(2),
                )
                assertEquals(
                    "an unfocused bar",
                    TerminalGlFill(220, 0, 400, 32, DesktopPalette.LIGHT.surfaceContainerHigh),
                    b.under[1],
                )
                assertTrue(
                    "a title chip and a Fullscreen icon",
                    a.under.count { it is TerminalGlPicture } == 2,
                )
                assertEquals(
                    "the terminal area",
                    TerminalGlFill(0, 32, 180, 240, DesktopColors.BLACK),
                    a.under.last(),
                )
                assertTrue(
                    "the grid's outline over it",
                    a.over.any { it is TerminalGlFill && it.color == DesktopColors.PANE_OUTLINE },
                )
                assertTrue("the grip", a.over.any { it is TerminalGlPicture })
                assertEquals(
                    "focus borders",
                    DesktopPalette.LIGHT.primary,
                    (a.over.last() as TerminalGlFill).color,
                )
                assertEquals(DesktopColors.GRAY, (b.over.last() as TerminalGlFill).color)
                val placed = view!!.glView.placementsForTesting().sortedBy { it[1] }
                assertEquals(
                    "each tile's pane at its content's corner, in its layer",
                    listOf(listOf(1f, 0f, 32f), listOf(0f, 220f, 32f)),
                    placed.map { it.take(3) },
                )
                assertTrue("within its tile", placed.all { it[3] <= it[1] + 180f && it[4] <= 240f })
            }
            // b off the desktop: it goes, and past the grace its output pauses while a's runs.
            size(200)
            frame()
            compose.runOnUiThread {
                assertEquals(
                    "b's layer goes",
                    listOf(1f),
                    view!!.glView.chromeForTesting().layers.map { it.layer },
                )
                assertEquals(listOf(1f), view!!.glView.placementsForTesting().map { it[0] })
                shadowOf(Looper.getMainLooper())
                    .idleFor(Duration.ofMillis(OutputVisibility.HIDDEN_GRACE_MILLIS + 1_000))
            }
            compose.runOnUiThread {
                assertNotNull("a shows", connection("a").outputWindows.last())
                assertNull("b is off the desktop", connection("b").outputWindows.last())
            }
            // Fullscreen: a alone over the desktop, at its temporary fit.
            size(400)
            compose.runOnUiThread { runBlocking { assertTrue(f.owner.fullscreen("a").await()) } }
            frame()
            compose.runOnUiThread {
                val chrome = view!!.glView.chromeForTesting()
                assertEquals(
                    TerminalGlFill(0, 0, 400, 302, DesktopPalette.LIGHT.surface),
                    chrome.layers.single().under.first(),
                )
                assertEquals(
                    "a 32 dp bar",
                    TerminalGlFill(0, 0, 400, 32, DesktopPalette.LIGHT.primaryContainer),
                    chrome.layers.single().under[1],
                )
            }
            compose.runOnUiThread {
                runBlocking {
                    assertTrue(f.owner.settings.update { it.copy(wholePixelRows = true) }.await())
                }
            }
            frame()
            assertTrue(f.preferencesRepo.saved.wholePixelRows)
            // Fullscreen shows a's fit in place of its saved grid.
            val saved = f.repo.saved.tiles.first { it.id == "a" }.grid
            settleGrid(f.owner.controller("a")!!) { it.frame.value?.grid != saved }
            compose.runOnUiThread {
                runBlocking {
                    assertTrue(f.owner.settings.update { it.copy(wholePixelRows = false) }.await())
                }
            }
            frame()
            val fontGeometry =
                com.tntmux.terminal.gl.TerminalFontGeometry(android.graphics.Typeface.MONOSPACE)
            val expected =
                f.repo.saved
                    .fullscreenFits(
                        emptyMap(),
                        400,
                        270,
                        activity.get().resources.displayMetrics.density,
                        { font -> fontGeometry.cellWidth(font) to fontGeometry.cellHeight(font) },
                    )
                    .getValue("a")
            settleGrid(f.owner.controller("a")!!) { it.frame.value?.grid == expected }
            assertFalse(f.preferencesRepo.saved.wholePixelRows)
            // Hidden (another route on screen), it draws and presents nothing.
            compose.runOnUiThread { view!!.shown = false }
            frame()
            compose.runOnUiThread {
                assertEquals(
                    emptyList<TerminalGlChromeLayer>(),
                    view!!.glView.chromeForTesting().layers,
                )
                assertEquals(emptyList<List<Float>>(), view!!.glView.placementsForTesting())
                shadowOf(Looper.getMainLooper())
                    .idleFor(Duration.ofMillis(OutputVisibility.HIDDEN_GRACE_MILLIS + 1_000))
            }
            compose.runOnUiThread {
                assertNull("nothing shows", connection("a").outputWindows.last())
            }
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun theDesktopAppliesTheOutputCapAndTheTerminalTextChoiceToEveryTerminal() {
        // An accessibility service that doesn't explore by touch (a password manager, say) gets
        // terminal lines only
        // with Terminal text for all accessibility services on.
        shadowOf(
                activity
                    .get()
                    .getSystemService(android.view.accessibility.AccessibilityManager::class.java),
            )
            .apply {
                setEnabled(true)
                setTouchExplorationEnabled(false)
            }
        val f =
            SavedWorkspaceFixture(
                desktopCollection().copy(autoResume = false),
                preferences =
                    SavedPreferences(
                        keysWithoutKeyboard = false,
                        limitOutputFrameRate = true,
                        terminalTextForAllAccessibility = true,
                    ),
            )
        val pacing = com.tntmux.terminal.termlib.TerminalOutputPacing
        var view: DesktopView? = null
        fun frame() = compose.runOnIdle {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }
        try {
            onMain {
                f.owner.foregroundEntry(deliberate = false)
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view!!.shown = true
            }
            frame()
            compose.runOnIdle {
                assertEquals(30f, pacing.maxOutputFps)
                assertTrue(view!!.scene.value.readsLines)
            }
            compose.runOnIdle {
                runBlocking {
                    assertTrue(
                        f.owner.settings.update { it.copy(limitOutputFrameRate = false) }.await(),
                    )
                    assertTrue(
                        f.owner.settings
                            .update { it.copy(terminalTextForAllAccessibility = false) }
                            .await(),
                    )
                }
            }
            frame()
            compose.runOnIdle {
                assertNull(pacing.maxOutputFps)
                assertFalse(view!!.scene.value.readsLines)
            }
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                pacing.maxOutputFps = null
                f.close()
            }
        }
    }

    @Test
    fun theDesktopSchedulesNothingWhileItsTerminalsSitStill() {
        // Sitting still costs the main thread nothing: no timer stays scheduled. A timer per pane,
        // such as a history
        // notice that samples every 500 ms, multiplies the cycles of the benchmark suite's
        // focused_idle scenario. The
        // cursor blinks on the GL thread, not here.
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        var view: DesktopView? = null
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
            // Past every one-shot settle, debounce and grace (the longest is a few seconds).
            idle(20_000)
            assertEquals(
                Duration.ZERO,
                compose.runOnUiThread { shadowOf(Looper.getMainLooper()).nextScheduledTaskTime },
            )
        } finally {
            compose.runOnUiThread {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun whileItsTileRefreshesOrSwitchesWindowsOneFingerStillScrollsItsHistoryAndNothingElseActs() {
        // While a refresh waits for its screen or a window switch saves, the focused tile's input
        // is off, but one
        // finger still scrolls its history. Nothing else of the tile acts then.
        // Tile a's window is split into panes 7 (focused) and 8; each session also has window 92.
        val f =
            SavedWorkspaceFixture(
                desktopCollection(),
                native = true,
                transformSnapshot = { screen ->
                    val window = screen.windows.single()
                    val pane = window.panes.single().copy(width = 39u)
                    screen.copy(
                        windows =
                            listOf(
                                window.copy(
                                    layoutToken = "split",
                                    width = 80u,
                                    height = 24u,
                                    panes = listOf(pane, pane.copy(id = 8u, x = 40u, width = 40u)),
                                ),
                                window.copy(
                                    id = 92u,
                                    name = "",
                                    active = false,
                                    panes = window.panes.map { it.copy(id = 109u) },
                                ),
                            ),
                    )
                },
            )
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        val gate = CompletableDeferred<Unit>()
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
            val a = f.owner.controller("a")!!
            fun sent() = compose.runOnUiThread {
                f.raw.connections.joinToString("") { c ->
                    c.inputs.joinToString("") { it.second.decodeToString() }
                }
            }
            fun focusedPane() = compose.runOnUiThread {
                (a.state.value as TerminalUiState.Live).paneId
            }
            val panes = compose.runOnUiThread { view!!.terminalPanes().associateBy { it.id } }
            val pane = panes.getValue(7u)
            fun history() = compose.runOnUiThread { view!!.tileHistoriesForTesting().getValue(7u) }
            // Three hundred lines of history in pane 7.
            fun lines() {
                compose.runOnUiThread {
                    a.frame.value!!
                        .panes
                        .first { it.snapshot.id == 7uL }
                        .engine
                        .emulator
                        .value!!
                        .writeInput(
                            (1..300).joinToString("") { "\r\nhistory-$it" }.encodeToByteArray(),
                        )
                }
                compose.waitUntil(5_000) {
                    frame()
                    compose.runOnUiThread { history().maxScrollback } >= 250
                }
            }
            lines()
            assertEquals(7uL, focusedPane())
            fun back() = compose.runOnUiThread { history().scrollbackPosition }
            // Below the refresh's notice, which covers the top of the terminal (a touch there is
            // the notice's).
            val (x, y) = pane.left + 20 * pane.cellWidth to pane.top + 10.5f * pane.cellHeight
            fun touch(action: Int, dy: Float = 0f) = touchView(view!!, action, Triple(0, x, y + dy))
            fun scrolls(state: String) {
                // One finger past the grace and the slop scrolls whole rows, and flings on release.
                val before = back()
                touch(android.view.MotionEvent.ACTION_DOWN)
                idle(50)
                touch(android.view.MotionEvent.ACTION_MOVE, 40f)
                idle(16)
                touch(android.view.MotionEvent.ACTION_MOVE, 40f + 3.5f * pane.cellHeight)
                assertEquals("$state: whole rows as it goes", before + 3, back())
                touch(android.view.MotionEvent.ACTION_UP, 40f + 3.5f * pane.cellHeight)
                idle(200)
                assertTrue("$state: the release flings", back() > before + 3)
                // A held finger selects nothing: moving on, it scrolls.
                val held = back()
                touch(android.view.MotionEvent.ACTION_DOWN)
                idle(android.view.ViewConfiguration.getLongPressTimeout() + 100L)
                touch(android.view.MotionEvent.ACTION_MOVE, 40f)
                idle(16)
                touch(android.view.MotionEvent.ACTION_MOVE, 40f + 3.5f * pane.cellHeight)
                assertEquals("$state: a held finger moving on scrolls", held + 3, back())
                touch(android.view.MotionEvent.ACTION_UP, 40f + 3.5f * pane.cellHeight)
                idle(200)
                assertNull(
                    "$state: a hold selects nothing",
                    compose.runOnUiThread { view!!.selectionShown() },
                )
                // A tap on the other pane focuses nothing.
                val other =
                    panes.getValue(8u).let {
                        it.left + 20 * it.cellWidth to it.top + 10.5f * it.cellHeight
                    }
                touchView(
                    view!!,
                    android.view.MotionEvent.ACTION_DOWN,
                    Triple(0, other.first, other.second),
                )
                touchView(
                    view!!,
                    android.view.MotionEvent.ACTION_UP,
                    Triple(0, other.first, other.second),
                )
                idle(100)
                assertEquals("$state: a tap focuses no pane", 7uL, focusedPane())
                assertEquals("$state: no input", "", sent())
            }

            // A refresh waiting for its screen after a return.
            compose.runOnUiThread { f.owner.backgrounded() }
            frame()
            compose.runOnUiThread {
                f.raw.connections.forEach { it.outputGate = gate }
                f.owner.foregroundEntry(deliberate = false)
            }
            compose.waitUntil(2_000) {
                frame()
                a.outputSuspended.value &&
                    compose.runOnUiThread { view!!.scene.value.inTile } == "a"
            }
            scrolls("refreshing")
            compose.runOnUiThread { gate.complete(Unit) }
            compose.waitUntil(2_000) {
                frame()
                !a.outputSuspended.value
            }

            // A window switch while its choice saves: the old window's history (the fresh screen's)
            // still scrolls.
            lines()
            compose.runOnUiThread {
                f.repo.gateOnWrite = f.repo.writes + 1
                f.repo.writeGate = CompletableDeferred()
                f.owner.switchWindow("a", 92u)
            }
            compose.waitUntil(2_000) {
                frame()
                a.windowSwitch.value.pending
            }
            scrolls("switching")
            compose.runOnUiThread { f.repo.writeGate!!.complete(Unit) }
            compose.waitUntil(2_000) {
                frame()
                a.binding.value?.windowId == 92uL
            }
        } finally {
            compose.runOnIdle {
                gate.complete(Unit)
                f.repo.writeGate?.complete(Unit)
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun aTapClicksTheFocusedPanesApplication() = touchingTerminal {
        assertEquals(7uL, focusedPane())
        // One finger is the focused pane's program's mouse: a tap on pane 7 clicks.
        touch(MotionEvent.ACTION_DOWN, one(at(7u, 10.5f, 4.5f)))
        touch(MotionEvent.ACTION_UP, one(at(7u, 10.5f, 4.5f)))
        compose.waitUntil(2_000) {
            frame()
            sent().isNotEmpty()
        }
        assertEquals("\u001b[<0;11;5M\u001b[<0;11;5m", sent())
    }

    @Test
    fun aFingerScrollsAnUnfocusedPaneByWholeRowsAndATapStopsItsFling() = touchingTerminal {
        fillHistory()
        touch(MotionEvent.ACTION_DOWN, one(middle))
        touch(MotionEvent.ACTION_MOVE, one(middle, dy = 40f))
        assertEquals("within the grace, nothing", 0, back(8u))
        idle(50)
        touch(MotionEvent.ACTION_MOVE, one(middle, dy = 40f))
        assertEquals("deciding scrolls nothing yet", 0, back(8u))
        idle(16)
        // Whole rows as it goes, the rest carried.
        touch(MotionEvent.ACTION_MOVE, one(middle, dy = 40f + 3.5f * rowHeight))
        assertEquals(3, back(8u))
        idle(16)
        touch(MotionEvent.ACTION_MOVE, one(middle, dy = 40f + 6.5f * rowHeight))
        touch(MotionEvent.ACTION_UP, one(middle, dy = 40f + 6.5f * rowHeight))
        assertEquals(6, back(8u))
        // A touch stops a fling, and as a tap (shorter than a long press) focuses its pane.
        touch(MotionEvent.ACTION_DOWN, one(middle))
        idle(200)
        assertEquals(6, back(8u))
        touch(MotionEvent.ACTION_UP, one(middle))
        compose.waitUntil(2_000) {
            frame()
            focusedPane() == 8uL
        }
        assertEquals("no input for any of it", "", sent())
    }

    @Test
    fun aScrollFromAnotherSourceStopsAHistoryFling() = touchingTerminal {
        startInHistory()
        drag(3.5f)
        val flung = back(8u)
        compose.runOnUiThread { histories.getValue(8u).scrollBy(1) }
        idle(500)
        assertEquals(flung + 1, back(8u))
    }

    @Test
    fun aHistoryFlingSlowsToRestInEitherDirection() = touchingTerminal {
        startInHistory()
        drag(3.5f)
        val released = back(8u)
        idle(1_000)
        assertTrue("it flings on: ${back(8u)} after $released", back(8u) > released)
        val rested = back(8u)
        idle(500)
        assertEquals(rested, back(8u))
        drag(-3.5f)
        idle(1_000)
        assertTrue(back(8u) in 0 until rested)
    }

    @Test
    fun aHistoryFlingReachesBothEndsEvenWithFractionalRowHeights() = touchingTerminal {
        startInHistory()
        compose.runOnUiThread {
            histories.getValue(8u).scrollToBottom()
            histories.getValue(8u).scrollBy(9)
        }
        drag(-3.5f)
        idle(1_000)
        assertEquals(0, back(8u))
        val top = compose.runOnUiThread { histories.getValue(8u).maxScrollback }
        compose.runOnUiThread { histories.getValue(8u).scrollBy(top - 9) }
        drag(3.5f)
        idle(1_000)
        assertEquals(top, back(8u))
    }

    @Test
    fun aTapFocusesTheOtherPaneOnlyOncePaneEditingEnds() = touchingTerminal {
        focusPane(8u)
        compose.runOnUiThread { a.setPaneEditMode(PaneEditMode.REARRANGE) }
        frame()
        touch(MotionEvent.ACTION_DOWN, one(at(7u, 10.5f, 4.5f)))
        touch(MotionEvent.ACTION_UP, one(at(7u, 10.5f, 4.5f)))
        frame()
        assertEquals(8uL, focusedPane())
        compose.runOnUiThread { a.setPaneEditMode(PaneEditMode.NONE) }
        frame()
        // Pane 7, unfocused now: a tap focuses it, and then one finger is its program's mouse.
        val cell = at(7u, 10.5f, 4.5f)
        touch(MotionEvent.ACTION_DOWN, one(cell))
        touch(MotionEvent.ACTION_UP, one(cell))
        compose.waitUntil(2_000) {
            frame()
            focusedPane() == 7uL
        }
        frame()
        assertEquals("", sent())
    }

    @Test
    fun anApplicationClickFinishesImeComposition() = touchingTerminal {
        runBlocking {
            assertTrue(f.owner.settings.update { it.copy(keyboardSuggestions = true) }.await())
        }
        // (Once its first check of the screen, 300 ms on, is over: the editor then holds the
        // line until output changes it.)
        idle(350)
        val ime = compose.runOnUiThread {
            textEditor()!!.onCreateInputConnection(EditorInfo())!!
        }
        compose.runOnUiThread { assertTrue(ime.setComposingText("gti", 1)) }
        reports("gti")
        touch(MotionEvent.ACTION_DOWN, one(cell))
        touch(MotionEvent.ACTION_UP, one(cell))
        reports("\u001b[<0;11;5M\u001b[<0;11;5m")
        assertEquals("", compose.runOnUiThread { ime.getTextBeforeCursor(10, 0).toString() })
        runBlocking {
            assertTrue(f.owner.settings.update { it.copy(keyboardSuggestions = false) }.await())
        }
        frame()
    }

    @Test
    fun aLinkTakesTheTapInEitherPaneAndItsNeighbouringCellStillClicks() = touchingTerminal {
        writeLinks()
        tap(at(7u, 3.5f, 2.5f))
        assertEquals("https://example.com/7", link())
        compose.onNodeWithTag("Link URL").assertTextEquals("https://example.com/7")
        compose.onNodeWithText("Copy").performClick()
        compose.waitForIdle()
        assertNull(link())
        assertEquals(
            "https://example.com/7",
            activity
                .get()
                .getSystemService(android.content.ClipboardManager::class.java)
                .primaryClip!!
                .getItemAt(0)
                .text
                .toString(),
        )
        assertEquals("", sent())
        // Pane 8's, whose program doesn't take the mouse: it opens, and its pane stays
        // unfocused.
        tap(at(8u, 6.5f, 2.5f))
        assertEquals("https://example.com/8", link())
        compose.onNodeWithText("Open").performClick()
        compose.waitForIdle()
        assertEquals(
            android.net.Uri.parse("https://example.com/8"),
            shadowOf(activity.get()).nextStartedActivity.data,
        )
        // (A tap's focus lands within a few frames, on the main thread.)
        repeat(5) { frame() }
        assertEquals(7uL, focusedPane())
        // Past it, the cell is the program's again; a link that isn't the web's only copies.
        tap(at(7u, 7.5f, 2.5f))
        reports("\u001b[<0;8;3M\u001b[<0;8;3m")
    }

    @Test
    fun aLinkOverASelectionOpensBeforeTheApplicationReceivesAClick() = touchingTerminal {
        fillHistory()
        writeLinks()
        // Over a selection (a hold's, in pane 8) the program's click shows the link under it
        // too, sending nothing.
        touch(MotionEvent.ACTION_DOWN, one(at(8u, 2.5f, 5.5f)))
        idle(android.view.ViewConfiguration.getLongPressTimeout() + 50L)
        touch(MotionEvent.ACTION_UP, one(at(8u, 2.5f, 5.5f)))
        frame()
        assertNotNull(compose.runOnUiThread { view.selectionShown() })
        tap(at(7u, 3.5f, 2.5f))
        assertEquals("https://example.com/7", link())
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Copy").performClick()
        frame()
        assertNull(compose.runOnUiThread { view.selectionShown() })
        assertNull(link())
        assertEquals("", sent())
    }

    @Test
    fun aLocalFileLinkDoesNotOfferToOpenABrowser() = touchingTerminal {
        compose.runOnUiThread { view.popups.link = "file:///etc/hosts" }
        compose.onNodeWithText("Open").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertNull(link())
    }

    @Test
    fun aHorizontalDragReportsApplicationMouseCells() = touchingTerminal {
        val cellWidth = panes.getValue(7u).cellWidth
        touch(MotionEvent.ACTION_DOWN, one(cell))
        idle(50)
        touch(
            MotionEvent.ACTION_MOVE,
            one(cell, dx = 3 * cellWidth.coerceAtLeast(8f)),
        )
        touch(
            MotionEvent.ACTION_UP,
            one(cell, dx = 3 * cellWidth.coerceAtLeast(8f)),
        )
        val dragged = (10.5f + 3 * cellWidth.coerceAtLeast(8f) / cellWidth).toInt() + 1
        reports("\u001b[<0;11;5M\u001b[<32;$dragged;5M\u001b[<0;$dragged;5m")
    }

    @Test
    fun aVerticalDragSendsWheelReportsAndDoesNotFling() = touchingTerminal {
        touch(MotionEvent.ACTION_DOWN, one(cell))
        idle(50)
        touch(
            MotionEvent.ACTION_MOVE,
            one(cell, dy = 4 * rowHeight.coerceAtLeast(5f)),
        )
        touch(
            MotionEvent.ACTION_UP,
            one(cell, dy = 4 * rowHeight.coerceAtLeast(5f)),
        )
        compose.waitUntil(2_000) {
            frame()
            sent().isNotEmpty()
        }
        val wheel = sent()
        assertTrue(wheel, wheel.matches(Regex("(?:\\u001b\\[<64;11;5M)+")))
        compose.runOnUiThread { connection.inputs.clear() }
        idle(1_000)
        assertEquals("", sent())
    }

    @Test
    fun aHeldFingerPressesDragsAndReleasesTheApplicationMouse() = touchingTerminal {
        touch(MotionEvent.ACTION_DOWN, one(cell))
        idle(android.view.ViewConfiguration.getLongPressTimeout() + 50L)
        reports("\u001b[<0;11;5M")
        touch(MotionEvent.ACTION_MOVE, one(cell, dy = 2 * rowHeight))
        touch(MotionEvent.ACTION_UP, one(cell, dy = 2 * rowHeight))
        reports("\u001b[<32;11;7M\u001b[<0;11;7m")
    }

    @Test
    fun losingPaneFocusReleasesTheApplicationMouseOnce() = touchingTerminal {
        // Focus leaving the pane mid-press releases it, once, where it was; the rest of the
        // touch sends nothing.
        touch(MotionEvent.ACTION_DOWN, one(cell))
        idle(android.view.ViewConfiguration.getLongPressTimeout() + 50L)
        reports("\u001b[<0;11;5M")
        compose.runOnUiThread { a.focusPane(8u) }
        compose.waitUntil(2_000) {
            frame()
            focusedPane() == 8uL
        }
        touch(MotionEvent.ACTION_MOVE, one(cell, dy = 2 * rowHeight))
        touch(MotionEvent.ACTION_UP, one(cell, dy = 2 * rowHeight))
        reports("\u001b[<0;11;5m")
    }

    @Test
    fun losingTileFocusReleasesTheApplicationMouseOnce() = touchingTerminal {
        // So does focus leaving the tile.
        touch(MotionEvent.ACTION_DOWN, one(cell))
        idle(android.view.ViewConfiguration.getLongPressTimeout() + 50L)
        reports("\u001b[<0;11;5M")
        compose.runOnUiThread { f.owner.clearFocus() }
        compose.waitUntil(2_000) {
            frame()
            f.repo.saved.focusedTileId == null
        }
        frame()
        touch(MotionEvent.ACTION_MOVE, one(cell, dy = 2 * rowHeight))
        touch(MotionEvent.ACTION_UP, one(cell, dy = 2 * rowHeight))
        reports("\u001b[<0;11;5m")
        runBlocking { assertTrue(f.owner.focus("a").await()) }
        frame()
    }

    @Test
    fun zoomingDuringAPressReleasesTheApplicationMouseOnce() = touchingTerminal {
        // A terminal that moves or resizes ends the touch on it: a zoom mid-press releases it.
        touch(MotionEvent.ACTION_DOWN, one(cell))
        idle(android.view.ViewConfiguration.getLongPressTimeout() + 50L)
        reports("\u001b[<0;11;5M")
        runBlocking {
            assertTrue(f.owner.setViewport(DesktopViewport(0f, 0f, 1.25f)).await())
        }
        frame()
        reports("\u001b[<0;11;5m")
        touch(MotionEvent.ACTION_MOVE, one(cell, dy = 2 * rowHeight))
        touch(MotionEvent.ACTION_UP, one(cell, dy = 2 * rowHeight))
        idle(100)
        assertEquals("", sent())
        runBlocking {
            assertTrue(f.owner.setViewport(DesktopViewport(-40f, 0f, 1f)).await())
        }
        frame()
    }

    @Test
    fun aKeyboardEdgeHoldSendsNoApplicationMousePress() = touchingTerminal {
        // A hold at the desktop's bottom edge belongs to the keyboard pull, so the mouse never
        // presses.
        val lowest =
            compose
                .runOnUiThread { view.terminalPanes().first { it.id == 7uL } }
                .let { it.top + it.rows * it.cellHeight }
        runBlocking {
            assertTrue(
                f.owner.setViewport(DesktopViewport(0f, lowest - 298f, 1f)).await(),
            )
        }
        frame()
        val moved = compose.runOnUiThread {
            view.terminalPanes().first { it.id == 7uL }
        }
        val edge = moved.left + 10.5f * moved.cellWidth to 296f
        assertTrue(
            "on pane 7's last row, at the desktop's bottom edge",
            moved.holds(edge.first, edge.second),
        )
        touch(MotionEvent.ACTION_DOWN, one(edge))
        idle(android.view.ViewConfiguration.getLongPressTimeout() + 50L)
        touch(MotionEvent.ACTION_UP, one(edge))
        frame()
        assertEquals("", sent())
        runBlocking {
            assertTrue(f.owner.setViewport(DesktopViewport(-40f, 0f, 1f)).await())
        }
        frame()
    }

    @Test
    fun twoFingersScrollTheMousePanesHistoryAndOneFingerCanContinue() = touchingTerminal {
        fillHistory()
        val left = at(7u, 8f, 2f)
        val right = at(7u, 30f, 2f)
        touch(MotionEvent.ACTION_DOWN, one(left))
        touch(
            MotionEvent.ACTION_POINTER_DOWN,
            one(left),
            Triple(1, right.first, right.second),
            index = 1,
        )
        idle(16)
        touch(
            MotionEvent.ACTION_MOVE,
            one(left, dy = 6 * rowHeight),
            Triple(1, right.first, right.second + 6 * rowHeight),
        )
        idle(16)
        touch(
            MotionEvent.ACTION_MOVE,
            one(left, dy = 9 * rowHeight),
            Triple(1, right.first, right.second + 9 * rowHeight),
        )
        touch(
            MotionEvent.ACTION_POINTER_UP,
            one(left, dy = 9 * rowHeight),
            Triple(1, right.first, right.second + 9 * rowHeight),
            index = 1,
        )
        touch(MotionEvent.ACTION_UP, one(left, dy = 9 * rowHeight))
        assertTrue(back(7u) >= 3)
        val released = back(7u)
        idle(500)
        assertEquals("no fling after two fingers", released, back(7u))
        assertEquals("", sent())
        // Back in its history the program's mouse waits: one finger scrolls the history instead
        // (below the history notice, whose touches aren't the terminal's).
        frame()
        val scrolledBack = back(7u)
        val below = at(7u, 10.5f, 12.5f)
        touch(MotionEvent.ACTION_DOWN, one(below))
        idle(50)
        touch(MotionEvent.ACTION_MOVE, one(below, dy = 40f))
        idle(16)
        touch(MotionEvent.ACTION_MOVE, one(below, dy = 40f + 2.5f * rowHeight))
        touch(MotionEvent.ACTION_CANCEL, one(below, dy = 40f + 2.5f * rowHeight))
        assertEquals(scrolledBack + 2, back(7u))
        assertEquals("", sent())
    }

    @Test
    fun pinchingInsideATerminalZoomsTheDesktopCamera() = touchingTerminal {
        val sizes = compose.runOnUiThread { connection.windowSizes.size }
        val savedGrid = f.repo.saved.tiles.first { it.id == "a" }.grid
        pinch()
        compose.waitUntil(2_000) {
            frame()
            camera().zoom > unzoomed.zoom
        }
        assertEquals(sizes, compose.runOnUiThread { connection.windowSizes.size })
        assertEquals(savedGrid, f.repo.saved.tiles.first { it.id == "a" }.grid)
        assertFalse(a.gridUpdate.value.pending)
        assertEquals("", sent())
        restoreCamera()
    }

    @Test
    fun pinchingInFullscreenChangesTextSizeAndPreservesTheDesktopGrid() = touchingTerminal {
        val savedGrid = f.repo.saved.tiles.first { it.id == "a" }.grid
        val before = compose.runOnUiThread { connection.windowSizes.size }
        runBlocking { assertTrue(f.owner.fullscreen("a").await()) }
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread { connection.windowSizes.size } > before
        }
        frame()
        pinch()
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread { f.owner.state.value.fullscreenScales.containsKey("a") }
        }
        assertEquals(unzoomed, camera())
        runBlocking { assertTrue(f.owner.fullscreen(null).await()) }
        compose.waitUntil(2_000) {
            frame()
            !a.gridUpdate.value.pending
        }
        frame()
        assertEquals(savedGrid, f.repo.saved.tiles.first { it.id == "a" }.grid)
    }

    @Test
    fun aPinchZoomsTheCameraWhileTheMovedTileAwaitsItsSave() = touchingTerminal {
        compose.runOnUiThread {
            f.repo.gateOnWrite = f.repo.writes + 1
            f.repo.writeGate = CompletableDeferred()
        }
        val title = at(7u, 20f, 0f).let { it.first to it.second - 10f }
        touch(MotionEvent.ACTION_DOWN, one(title))
        touch(MotionEvent.ACTION_MOVE, one(title, dx = 30f))
        touch(MotionEvent.ACTION_UP, one(title, dx = 30f))
        frame()
        val moving = compose.runOnUiThread { connection.windowSizes.size }
        pinch()
        assertEquals(moving, compose.runOnUiThread { connection.windowSizes.size })
        compose.runOnUiThread { f.repo.writeGate!!.complete(Unit) }
        compose.waitUntil(2_000) {
            frame()
            f.repo.saved.tiles.first { it.id == "a" }.bounds?.x != 0f &&
                camera().zoom > unzoomed.zoom
        }
        restoreCamera()
    }

    @Test
    fun twoFingersAcrossTilesZoomTheDesktop() = touchingTerminal {
        val other = 300f to 150f
        val crossed = compose.runOnUiThread { connection.windowSizes.size }
        touch(MotionEvent.ACTION_DOWN, one(centre))
        touch(
            MotionEvent.ACTION_POINTER_DOWN,
            one(centre),
            Triple(1, other.first, other.second),
            index = 1,
        )
        for (spread in listOf(20f, 40f, 60f)) {
            idle(16)
            touch(
                MotionEvent.ACTION_MOVE,
                one(centre, dx = -spread),
                Triple(1, other.first + spread, other.second),
            )
        }
        touch(
            MotionEvent.ACTION_POINTER_UP,
            one(centre, dx = -60f),
            Triple(1, other.first + 60f, other.second),
            index = 1,
        )
        touch(MotionEvent.ACTION_UP, one(centre, dx = -60f))
        idle(200)
        compose.waitUntil(2_000) {
            frame()
            camera() != unzoomed
        }
        assertEquals(crossed, compose.runOnUiThread { connection.windowSizes.size })
        restoreCamera()
    }

    @Test
    fun aThirdFingerTakesThePinchAwayFromTheTerminal() = touchingTerminal {
        val resized = compose.runOnUiThread { connection.windowSizes.size }
        compose.runOnUiThread { connection.inputs.clear() }
        touch(MotionEvent.ACTION_DOWN, one(centre, dx = -20f))
        touch(
            MotionEvent.ACTION_POINTER_DOWN,
            one(centre, dx = -20f),
            Triple(1, centre.first + 20f, centre.second),
            index = 1,
        )
        idle(16)
        touch(
            MotionEvent.ACTION_MOVE,
            one(centre, dx = -60f),
            Triple(1, centre.first + 60f, centre.second),
        )
        touch(
            MotionEvent.ACTION_POINTER_DOWN,
            one(centre, dx = -60f),
            Triple(1, centre.first + 60f, centre.second),
            Triple(2, centre.first, centre.second + 40f),
            index = 2,
        )
        idle(16)
        touch(
            MotionEvent.ACTION_MOVE,
            one(centre, dx = -50f, dy = 30f),
            Triple(1, centre.first + 70f, centre.second + 30f),
            Triple(2, centre.first + 10f, centre.second + 70f),
        )
        touch(
            MotionEvent.ACTION_CANCEL,
            one(centre, dx = -50f, dy = 30f),
            Triple(1, centre.first + 70f, centre.second + 30f),
            Triple(2, centre.first + 10f, centre.second + 70f),
        )
        idle(200)
        assertEquals(resized, compose.runOnUiThread { connection.windowSizes.size })
        assertEquals("", sent())
    }

    @Test
    fun draggingTheTitleLeavesTheTerminalsHistoryInPlace() = touchingTerminal {
        fillHistory()
        compose.runOnUiThread { histories.getValue(7u).scrollBy(5) }
        val heading = at(7u, 20f, 0f).let { it.first to it.second - 10f }
        touch(MotionEvent.ACTION_DOWN, one(heading))
        touch(MotionEvent.ACTION_MOVE, one(heading, dy = 30f))
        touch(MotionEvent.ACTION_UP, one(heading, dy = 30f))
        frame()
        assertEquals(5, back(7u))
    }

    @Test
    fun aLongLinkIsTruncatedAndOnlyOffersToCopy() = touchingTerminal {
        compose.runOnUiThread {
            view.popups.link = "https://example.com/" + "x".repeat(5_000)
        }
        compose
            .onNodeWithTag("Link URL")
            .assertTextEquals("https://example.com/" + "x".repeat(4_096 - 20) + "…")
        compose.onNodeWithText("Open").assertIsNotEnabled()
    }

    @Test
    fun openingAWebLinkNormalizesItsScheme() = touchingTerminal {
        compose.runOnUiThread { view.popups.link = "HTTP://example.com/" }
        compose.onNodeWithText("Open").performClick()
        compose.waitForIdle()
        assertEquals(
            android.net.Uri.parse("http://example.com/"),
            shadowOf(activity.get()).nextStartedActivity.data,
        )
    }

    @Test
    fun openingAWebLinkWithNoBrowserClosesItsPrompt() = touchingTerminal {
        shadowOf(activity.get().application).checkActivities(true)
        compose.runOnUiThread { view.popups.link = "https://example.com/" }
        compose.onNodeWithText("Open").performClick()
        compose.waitForIdle()
        assertNull(shadowOf(activity.get()).nextStartedActivity)
        assertNull(compose.runOnUiThread { view.popups.link })
        shadowOf(activity.get().application).checkActivities(false)
    }

    @Test
    fun hidingTheDesktopClosesItsLinkPrompt() = touchingTerminal {
        compose.runOnUiThread { view.popups.link = "https://example.com/" }
        compose.waitForIdle()
        compose.runOnUiThread { view.shown = false }
        compose.waitForIdle()
        assertNull(compose.runOnUiThread { view.popups.link })
    }

    private fun touchingTerminal(block: TerminalTouches.() -> Unit) {
        val desktop = TerminalTouches()
        try {
            desktop.start()
            desktop.block()
        } finally {
            desktop.close()
        }
    }

    /** Both panes track mouse input. The camera leaves the drawer's edge clear. */
    private inner class TerminalTouches {
        private val mode = MouseMode(MouseTracking.DRAG, true, false)
        val f =
            SavedWorkspaceFixture(
                desktopCollection().copy(viewport = DesktopViewport(-40f, 0f, 1f)),
                native = true,
                transformSnapshot = { screen ->
                    screen.copy(
                        windows =
                            screen.windows.map { w ->
                                val pane = w.panes.single().copy(width = 39u, mouseMode = mode)
                                w.copy(
                                    layoutToken = "split",
                                    width = 80u,
                                    height = 24u,
                                    panes = listOf(pane, pane.copy(id = 8u, x = 40u, width = 40u)),
                                )
                            },
                    )
                },
            )

        lateinit var view: DesktopView
        lateinit var a: TerminalController
        lateinit var panes: Map<ULong, TerminalPaneAt>
        lateinit var histories: Map<ULong, ScrollController>
        val connection
            get() = f.raw.connections.first { it.snapshots.first().sessionId == 42uL }

        val rowHeight
            get() = panes.getValue(8u).cellHeight

        val middle
            get() = at(8u, 20f, 12f)

        val cell
            get() = at(7u, 10.5f, 4.5f)

        val centre
            get() = at(7u, 20f, 12f)

        val unzoomed = f.repo.saved.viewport!!

        fun start() {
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
            frame()
            a = f.owner.controller("a")!!
            panes = compose.runOnUiThread { view.terminalPanes().associateBy { it.id } }
            histories = compose.runOnUiThread { view.tileHistoriesForTesting() }
        }

        fun close() = compose.runOnIdle {
            f.repo.writeGate?.complete(Unit)
            if (::view.isInitialized) view.release()
            activity.get().setContent {}
            f.close()
        }

        fun frame() = idle(16)

        fun sent() = compose.runOnUiThread {
            connection.inputs.joinToString("") { it.second.decodeToString() }
        }

        fun focusedPane() = (a.state.value as TerminalUiState.Live).paneId

        fun back(pane: ULong) = compose.runOnUiThread {
            histories.getValue(pane).scrollbackPosition
        }

        // A finger at the middle of a pane's cell (column, row).
        fun at(pane: ULong, column: Float, row: Float) =
            panes.getValue(pane).let {
                it.left + column * it.cellWidth to it.top + row * it.cellHeight
            }

        fun touch(action: Int, vararg fingers: Triple<Int, Float, Float>, index: Int = 0) =
            touchView(view, action, *fingers, index = index)

        fun one(p: Pair<Float, Float>, dy: Float = 0f, dx: Float = 0f) =
            Triple(0, p.first + dx, p.second + dy)

        fun fillHistory() {
            compose.runOnUiThread {
                for (pane in a.frame.value!!.panes) pane.engine.emulator.value!!.writeInput(
                    (1..300)
                        .joinToString("") { "\r\nhistory-${pane.snapshot.id}-$it" }
                        .encodeToByteArray(),
                )
            }
            compose.waitUntil(5_000) {
                frame()
                histories.values.all { it.maxScrollback >= 250 }
            }
        }

        fun startInHistory() {
            fillHistory()
            focusPane(8u)
            compose.runOnUiThread { histories.getValue(8u).scrollBy(6) }
            frame()
        }

        fun focusPane(id: ULong) {
            compose.runOnUiThread { a.focusPane(id) }
            compose.waitUntil(2_000) {
                frame()
                focusedPane() == id
            }
            frame()
        }

        fun drag(rows: Float) {
            touch(MotionEvent.ACTION_DOWN, one(middle))
            idle(50)
            touch(
                MotionEvent.ACTION_MOVE,
                one(middle, dy = 40f * Math.signum(rows)),
            )
            idle(16)
            touch(
                MotionEvent.ACTION_MOVE,
                one(middle, dy = 40f * Math.signum(rows) + rows * rowHeight),
            )
            touch(
                MotionEvent.ACTION_UP,
                one(middle, dy = 40f * Math.signum(rows) + rows * rowHeight),
            )
        }

        fun reports(expected: String) {
            compose.waitUntil(2_000) {
                frame()
                sent().length >= expected.length
            }
            assertEquals(expected, sent())
            compose.runOnUiThread { connection.inputs.clear() }
        }

        fun writeLinks() {
            compose.runOnUiThread {
                for (pane in a.frame.value!!.panes) pane.engine.emulator.value!!.writeInput(
                    ("\u001b[3;1H\u001b]8;id=x1;" +
                            "https://example.com/${pane.snapshot.id}\u001b\\open me\u001b]8;;\u001b\\")
                        .encodeToByteArray(),
                )
            }
            // Wait for the GL thread, which takes termlib's snapshots in real time, to take the
            // links a tap finds.
            compose.waitUntil(2_000) {
                frame()
                compose.runOnUiThread {
                    a.frame.value!!.panes.all {
                        val emulator = it.engine.emulator.value!!
                        "2:open me" in emulator.hyperlinksForTesting() &&
                            "open me" in view.glView.shownTextForTesting(emulator)
                    }
                }
            }
        }

        fun link() = compose.runOnUiThread { view.popups.link }

        fun tap(p: Pair<Float, Float>) {
            tap(view, p.first, p.second)
            frame()
        }

        fun camera() = f.repo.saved.viewport!!

        fun restoreCamera() {
            runBlocking { assertTrue(f.owner.setViewport(unzoomed).await()) }
            frame()
        }

        fun pinch() {
            touch(MotionEvent.ACTION_DOWN, one(centre, dx = -20f))
            touch(
                MotionEvent.ACTION_POINTER_DOWN,
                one(centre, dx = -20f),
                Triple(1, centre.first + 20f, centre.second),
                index = 1,
            )
            for (spread in listOf(40f, 60f, 80f)) {
                idle(16)
                touch(
                    MotionEvent.ACTION_MOVE,
                    one(centre, dx = -spread),
                    Triple(1, centre.first + spread, centre.second),
                )
            }
            touch(
                MotionEvent.ACTION_POINTER_UP,
                one(centre, dx = -80f),
                Triple(1, centre.first + 80f, centre.second),
                index = 1,
            )
            touch(MotionEvent.ACTION_UP, one(centre, dx = -80f))
            idle(200)
        }
    }

    @Test
    fun desktopViewWakesWithoutTouchAfterPreAttachScheduleDetachReattachAndLateRuntimeAdmit() {
        val secondHost = beta
        val collection =
            desktopCollection().let { saved ->
                saved.copy(
                    tiles =
                        saved.tiles.map { tile ->
                            if (tile.id == "b")
                                tile.copy(
                                    hostId = secondHost.id,
                                    hostFingerprint = secondHost.connectionFingerprint(),
                                )
                            else tile
                        },
                )
            }
        val f = SavedWorkspaceFixture(collection, native = true)
        f.catalog.value = HostCatalog(hosts = listOf(host(), secondHost))
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }
        var view: DesktopView? = null
        val container = FrameLayout(activity.get())
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                // Match MainActivity.onCreate(): set shown = true BEFORE attaching to a window.
                view!!.shown = true
                container.addView(view, FrameLayout.LayoutParams(400, 302))
                activity.get().setContentView(container)
                f.owner.foregroundEntry(deliberate = false)
            }
            frame()
            compose.runOnUiThread { f.owner.resume() }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            compose.runOnUiThread {
                assertEquals(2, view!!.glView.placementsForTesting().size)
            }

            // Detach while a scheduled animation update is pending, then reattach at the same size
            // without touching the screen.
            compose.runOnUiThread {
                view!!.shown = false
                view!!.shown = true
                container.removeView(view)
                container.addView(view, FrameLayout.LayoutParams(400, 302))
                container.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(
                        400,
                        android.view.View.MeasureSpec.EXACTLY,
                    ),
                    android.view.View.MeasureSpec.makeMeasureSpec(
                        302,
                        android.view.View.MeasureSpec.EXACTLY,
                    ),
                )
                container.layout(0, 0, 400, 302)
            }
            // Immediately after same-size reattach layout (before any touch), layout must have
            // re-published the scene instead of skipping because laidOutSurface was stale.
            compose.runOnUiThread {
                assertEquals(
                    "Same-size reattach must refresh the GL scene without waiting for touch",
                    2,
                    view!!.glView.placementsForTesting().size,
                )
            }

            // Now retire tile b's controller by removing beta from the catalog while tile a stays
            // Live (so workspace phase stays RUNNING and state.attention stays empty), then restore
            // beta and call resume(). Tile b is re-admitted, advancing runtimeVersion without
            // changing owner.state, and DesktopView presents tile b without a user touch.
            val versionBeforeReAdmit = f.owner.runtimeVersion.value
            compose.runOnUiThread {
                f.catalog.value = HostCatalog(hosts = listOf(host()))
            }
            frame()
            compose.waitUntil(2_000) {
                frame()
                f.owner.controller("b") == null
            }
            assertTrue(f.owner.state.value.attention.isEmpty())
            compose.runOnUiThread {
                f.catalog.value = HostCatalog(hosts = listOf(host(), secondHost))
            }
            frame()
            compose.runOnUiThread { f.owner.resume() }
            compose.waitUntil(3_000) {
                frame()
                f.owner.controller("b")?.state?.value is TerminalUiState.Live &&
                    view!!.glView.placementsForTesting().size == 2
            }
            assertTrue(f.owner.runtimeVersion.value > versionBeforeReAdmit)
            assertEquals(
                "Re-admitted tile b must be presented on GL without any touch",
                2,
                compose.runOnUiThread { view!!.glView.placementsForTesting().size },
            )
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }
}
