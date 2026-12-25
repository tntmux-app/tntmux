package com.tntmux.feature.desktop

import android.os.Looper
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.down
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.left
import androidx.compose.ui.test.moveBy
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.scale
import androidx.compose.ui.test.top
import androidx.compose.ui.test.up
import com.tntmux.core.connections.CreatedWindow
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.TmuxTargetService
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.TEXT_STEP
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.grid
import com.tntmux.terminal.termlib.visibleTextForTesting
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class DesktopDrawerInteractionTest : DesktopComposeHostTest() {
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDrawerOpensOnlyAfterTheEdgeHoldAndDrag() = withDrawer {
        // Nothing is over the desktop until something opens.
        assertEquals(
            View.GONE,
            compose.runOnUiThread { (view.getChildAt(view.childCount - 1)).visibility },
        )
        compose.onNodeWithText("Connections").assertDoesNotExist()

        // A quick swipe from the left edge is the system's Back, not the drawer's.
        touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 5f, 280f))
        idle(16)
        touch(android.view.MotionEvent.ACTION_MOVE, Triple(0, 250f, 280f))
        touch(android.view.MotionEvent.ACTION_UP, Triple(0, 250f, 280f))
        frame()
        assertFalse(drawerOpen())
        // Held still, it peeks; it follows the finger, and opens past half its width. The touch
        // is its own: focus stays.
        touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 5f, 280f))
        idle(350)
        assertEquals(
            true to 24f,
            compose.runOnUiThread { popups().drawer.claimed to popups().drawer.reveal },
        )
        assertEquals(
            View.VISIBLE,
            compose.runOnUiThread { (view.getChildAt(view.childCount - 1)).visibility },
        )
        // A tap on the peeking scrim (on the popups' own view) neither opens the drawer nor
        // ends the edge's claim.
        compose.onNodeWithContentDescription("Workspace menu").performTouchInput {
            click(Offset(300f, 100f))
        }
        assertEquals(
            true to false,
            compose.runOnUiThread { popups().drawer.claimed to popups().drawer.open },
        )
        touch(android.view.MotionEvent.ACTION_MOVE, Triple(0, 105f, 280f))
        assertEquals(124f, compose.runOnUiThread { popups().drawer.reveal })
        touch(android.view.MotionEvent.ACTION_UP, Triple(0, 105f, 280f))
        frame()
        assertFalse("short of half its 320 px", drawerOpen())
        swipeDrawerOpen()
        assertTrue(drawerOpen())
        assertEquals("a", f.repo.saved.focusedTileId)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDrawerListsWorkspaceActionsAndBackClosesIt() = withDrawer {
        openDrawer()
        // Its sections: the page, Add tile, the focused tile with its actions, the workspace's,
        // and Exit, set apart
        // with what it does. Its last entries are below the fold of this short desktop.
        compose.onNodeWithText("Workspace").assertIsDisplayed()
        compose.onNodeWithContentDescription("Add tile").assertIsDisplayed()
        compose.onNode(hasText("Focused tile") and isHeading()).assertIsDisplayed()
        compose.onNodeWithText("Tap a tile to act on it").assertDoesNotExist()
        compose.onNodeWithText("Show keyboard").assertExists()
        compose.onNodeWithText("Connections").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Disconnect all and close the app").assertExists()
        compose.onNodeWithText("Exit").assertExists()
        // Back closes it.
        compose.runOnUiThread { activity.get().onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertFalse(drawerOpen())
        compose.onNodeWithText("Connections").assertDoesNotExist()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aScrimTapOrHorizontalDragClosesTheDrawer() = withDrawer {
        // A tap on the scrim beyond its 320 px panel closes it, as does a left drag over it; a
        // vertical drag doesn't.
        openDrawer()
        compose.onNodeWithContentDescription("Workspace menu").performTouchInput {
            click(Offset(360f, 150f))
        }
        compose.waitForIdle()
        assertFalse(drawerOpen())
        openDrawer()
        compose.onNodeWithContentDescription("Workspace menu").performTouchInput {
            down(Offset(300f, 150f))
            moveBy(Offset(0f, 80f))
            up()
        }
        compose.waitForIdle()
        assertTrue("a vertical drag isn't the drawer's", drawerOpen())
        compose.onNodeWithContentDescription("Workspace menu").performTouchInput {
            down(Offset(300f, 150f))
            moveBy(Offset(-60f, 0f))
            moveBy(Offset(-200f, 0f))
            up()
        }
        compose.waitForIdle()
        assertFalse(drawerOpen())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDrawerOpensThePickerAndControlsTheFocusedKeyboard() = withDrawer {
        openDrawer()
        compose.onNodeWithContentDescription("Add tile").performClick()
        assertEquals(listOf("connections"), asked)
        assertFalse("an action closes it", drawerOpen())
        openDrawer()
        compose.onNodeWithText("Show keyboard").performScrollTo().performClick()
        assertTrue(compose.runOnUiThread { view.softKeyboardRequested })
        openDrawer()
        compose.onNodeWithText("Hide keyboard").performScrollTo().performClick()
        assertFalse(compose.runOnUiThread { view.softKeyboardRequested })
        // The focused tile's window steps, in its card: tiles a and b are in two sessions, so
        // none.
        openDrawer()
        compose.onNodeWithContentDescription("Next Window").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Previous Window").assertIsNotEnabled()
        compose.runOnUiThread { popups().drawer.open = false }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun locateAndPickerRevealBringTheirTileIntoView() = withDrawer {
        // Locate saves the desktop's camera on the focused tile, b here, at the zoom that fits it.
        runBlocking { assertTrue(f.owner.focus("b").await()) }
        openDrawer()
        compose
            .onNodeWithContentDescription("Locate focused window")
            .performScrollTo()
            .performClick()
        compose.waitUntil(2_000) {
            frame()
            f.repo.saved.viewport?.x == 220f
        }
        assertEquals(
            DesktopViewport(
                220f,
                0f,
                DesktopViewport.fit(listOf(TileRect(220f, 0f, 180f, 240f)), 400f, 302f).zoom,
            ),
            f.repo.saved.viewport,
        )
        // So does the Add tile picker's reveal of the tile it chose, once.
        compose.runOnUiThread { f.owner.requestReveal("a") }
        compose.waitUntil(2_000) {
            frame()
            f.repo.saved.viewport?.x == 0f
        }
        assertEquals("a", f.repo.saved.focusedTileId)
        assertNull(f.owner.reveal.value)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun clearingFocusHidesTileActionsUntilATileTakesFocus() = withDrawer {
        openDrawer()
        compose.onNodeWithText("Clear focus").performScrollTo().performClick()
        compose.waitUntil(2_000) {
            frame()
            f.repo.saved.focusedTileId == null
        }
        // With nothing focused, the tile's section says how to focus one, rather than offering
        // what nothing could do.
        openDrawer()
        compose.onNodeWithText("Tap a tile to act on it").assertIsDisplayed()
        for (gone in listOf("Show keyboard", "Clear focus", "Locate")) compose
            .onNodeWithText(gone)
            .assertDoesNotExist()
        compose.onNodeWithContentDescription("Next Window").assertDoesNotExist()
        compose.runOnUiThread { popups().drawer.open = false }
        // Back to a, with the camera on both tiles again.
        runBlocking {
            assertTrue(f.owner.focus("a").await())
            assertTrue(f.owner.setViewport(DesktopViewport(), true).await())
        }
        frame()
        assertEquals("a", compose.runOnUiThread { view.scene.value.inTile })
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun drawerOpenTilesAndConnectionsRouteOfferSessionSelectionAndFullscreen() = withDrawer {
        // Connections routes to the host-first Connections screen; Open tiles lives right inside
        // the drawer and reaches each tile's reconnect sheet and fullscreen.
        openDrawer()
        compose.onNodeWithText("Connections").performScrollTo().performClick()
        assertEquals(listOf("connections"), asked)
        assertFalse(drawerOpen())
        asked.clear()
        openDrawer()
        frame()
        assertTrue(compose.runOnUiThread { popups().drawer.open })
        fun more(tile: String) =
            compose.onNodeWithContentDescription(
                "More actions for " +
                    compose.runOnUiThread { popups().model.labels.getValue(tile) },
            )
        more("a").performScrollTo().performClick()
        compose.onNodeWithText("Choose session").performClick()
        // Its reconnect sheet, which lists the host's sessions: none here.
        assertEquals(emptyList<String>(), asked)
        assertFalse(drawerOpen())
        assertEquals("a", compose.runOnUiThread { popups().reconnecting })
        compose.onNodeWithText("No tmux sessions are running.").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        assertNull(compose.runOnUiThread { popups().reconnecting })
        openDrawer()
        more("b").performScrollTo().performClick()
        compose.onNodeWithText("Fullscreen").performClick()
        compose.waitUntil(2_000) {
            frame()
            f.repo.saved.fullscreenTileId == "b"
        }
        assertFalse(drawerOpen())
        runBlocking {
            assertTrue(f.owner.fullscreen(null).await())
            assertTrue(f.owner.focus("a").await())
        }
        frame()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDrawerRoutesToSettingsAndReopensImmediatelyForBack() = withDrawer {
        // Commands… is the tile menu's, not the drawer's.
        openDrawer()
        compose.onNodeWithText("Connections").assertExists()
        compose.onNodeWithText("Commands…").assertDoesNotExist()
        compose.onNodeWithText("Settings").performScrollTo().performClick()
        frame()
        assertFalse(compose.runOnUiThread { popups().open })
        assertEquals(listOf("settings"), asked)

        // Returning via Back reopens the drawer immediately (without slide-in animation) and Back
        // closes it again. Claiming an edge drag clears snapOpen so partial release settles.
        compose.runOnUiThread {
            view.shown = false
            view.openDrawerImmediately()
            view.shown = true
        }
        frame()
        assertTrue(compose.runOnUiThread { popups().drawer.open && popups().drawer.snapOpen })
        compose.onNodeWithText("Settings").assertIsDisplayed()
        compose.onNodeWithText("Workspace").performScrollTo().assertIsDisplayed()
        compose.runOnUiThread {
            popups().drawer.claimed = true
            assertFalse(popups().drawer.snapOpen)
            popups().drawer.claimed = false
            assertTrue(activity.get().onBackPressedDispatcher.hasEnabledCallbacks())
        }
        compose.runOnIdle { activity.get().onBackPressedDispatcher.onBackPressed() }
        frame()
        assertFalse(compose.runOnUiThread { popups().drawer.open || popups().drawer.snapOpen })

        // Hidden desktop popups (both the drawer and an active pane-edit bar) never keep Back
        // callbacks enabled while another navigation route owns the screen.
        val paneEditFrame = compose.runOnUiThread {
            requireNotNull(f.owner.controller("a")?.frame?.value)
        }
        compose.runOnUiThread {
            view.shown = false
            view.openDrawerImmediately()
            popups().paneEdit =
                PaneEditBarAt(
                    tileId = "a",
                    left = 0,
                    top = 0,
                    width = 180,
                    mode = com.tntmux.core.workspace.PaneEditMode.RESIZE,
                    frame = paneEditFrame,
                    divider = null,
                    source = null,
                    destination = null,
                    pending = false,
                    titles = emptyMap(),
                )
        }
        compose.waitForIdle()
        assertFalse(compose.runOnUiThread { popups().desktopShown })
        assertFalse(
            "hidden desktop popups must not enable Back callbacks",
            compose.runOnUiThread { activity.get().onBackPressedDispatcher.hasEnabledCallbacks() },
        )
        compose.runOnUiThread { view.shown = true }
        compose.waitForIdle()
        assertTrue(
            "visible desktop popups re-enable Back callbacks",
            compose.runOnUiThread { activity.get().onBackPressedDispatcher.hasEnabledCallbacks() },
        )
        compose.runOnUiThread {
            popups().drawer.open = false
            popups().paneEdit = null
        }
        frame()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun hidingTheDesktopClosesItsPopups() = withDrawer {
        // When a route hides the desktop, the desktop closes its popups.
        compose.runOnUiThread { popups().keyEditor = true }
        frame()
        assertTrue(compose.runOnUiThread { popups().covering })
        compose.runOnUiThread { view.shown = false }
        frame()
        assertFalse(compose.runOnUiThread { popups().open })
        compose.runOnUiThread { view.shown = true }
        frame()
        assertEquals(
            View.GONE,
            compose.runOnUiThread { (view.getChildAt(view.childCount - 1)).visibility },
        )
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun onlyTheTitleChipOpensItsWindowMenu() = withDrawer {
        // A tap on a title's chip opens its tile's menu: the session's windows and New window,
        // Commands…, text steps, Label tile…, Close tile. Elsewhere on the
        // title (between the 127 px chip and the Fullscreen button), nothing.
        tap(130f, 12f)
        assertNull(compose.runOnUiThread { popups().menu })
        tap(20f, 12f)
        compose
            .onNodeWithTag("Choose tmux window 92")
            .assertTextContains("Build shell")
            .performClick()
        compose.waitUntil(2_000) {
            frame()
            f.owner.controller("a")?.binding?.value?.windowId == 92uL
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun tileMenuTextStepsResizeTheGridOnDesktopAndOnlyTheTextInFullscreen() = withDrawer {
        // Bigger and Smaller text step a's window's grid in the same bounds, the menu staying
        // for the next step (a
        // pinch zooms the desktop).
        fun tileA() = f.repo.saved.tiles.first { it.id == "a" }
        compose.waitUntil(2_000) {
            frame()
            !f.owner.controller("a")!!.gridUpdate.value.pending
        }
        val bounds = tileA().bounds
        val grid = f.owner.controller("a")!!.frame.value!!.grid
        tap(20f, 12f)
        compose.onNodeWithTag("Bigger text a").performClick()
        compose.waitUntil(2_000) {
            frame()
            tileA().grid == grid.stepped(bigger = true)
        }
        assertEquals(bounds, tileA().bounds)
        compose.onNodeWithTag("Smaller text a").performClick()
        compose.waitUntil(2_000) {
            frame()
            tileA().grid == grid
        }
        compose.runOnUiThread { popups().menu = null }
        frame()
        // In fullscreen a step is the tile's temporary text, as a pinch there is; the saved
        // grid stays.
        runBlocking { assertTrue(f.owner.fullscreen("a").await()) }
        frame()
        tap(20f, 12f)
        compose.onNodeWithTag("Bigger text a").performClick()
        assertEquals(
            mapOf("a" to TEXT_STEP),
            compose.runOnUiThread { f.owner.state.value.fullscreenScales },
        )
        compose.onNodeWithTag("Smaller text a").performClick()
        compose.onNodeWithTag("Smaller text a").performClick()
        assertEquals(
            1f / TEXT_STEP,
            compose.runOnUiThread { f.owner.state.value.fullscreenScales.getValue("a") },
            1e-4f,
        )
        assertEquals(grid, tileA().grid)
        compose.runOnUiThread { popups().menu = null }
        runBlocking { assertTrue(f.owner.fullscreen(null).await()) }
        frame()
        assertEquals(
            emptyMap<String, Float>(),
            compose.runOnUiThread { f.owner.state.value.fullscreenScales },
        )
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun newWindowTargetsOneTileAndIgnoresARepeatWhilePending() = withDrawer {
        chooseBuildWindow()
        // New window makes a tmux window in a's session and shows it in a, adding no tile. One
        // for a tile that has
        // gone makes nothing; another while one is made does nothing.
        compose.runOnUiThread { popups().newWindow("gone") }
        frame()
        assertEquals(emptyList<String>(), created)
        tap(20f, 12f)
        compose.onNodeWithTag("New window a").performClick()
        assertNull(compose.runOnUiThread { popups().menu })
        tap(20f, 12f)
        compose.onNodeWithTag("New window a").performClick()
        creation.complete(Unit)
        compose.waitUntil(2_000) {
            frame()
            f.owner.controller("a")?.binding?.value?.windowId == 2uL
        }
        assertEquals(listOf("42 ''"), created)
        assertEquals(setOf("a", "b", "c", "d"), f.repo.saved.tiles.map { it.id }.toSet())
        assertEquals(2uL, f.repo.saved.tiles.first { it.id == "a" }.windowId)
        assertNull(compose.runOnUiThread { view.scene.value.error })
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun commandsOpenThePaletteAfterTheTargetTakesFocus() = withDrawer {
        tap(20f, 12f)
        compose.onNodeWithTag("Commands a").assertIsEnabled().performClick()
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread { popups().palette && popups().open && popups().menu == null }
        }
        compose.runOnUiThread { popups().palette = false }
        frame()
        // From an unfocused tile's menu (an accessibility service's Menu action focuses
        // nothing), it waits for that tile's
        // focus to save, then opens the palette, whose commands act on the focused tile.
        compose.runOnUiThread {
            f.repo.gateOnWrite = f.repo.writes + 1
            f.repo.writeGate = CompletableDeferred()
            popups().commands("b")
        }
        frame()
        assertFalse(compose.runOnUiThread { popups().palette })
        compose.runOnUiThread { f.repo.writeGate!!.complete(Unit) }
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread { popups().palette }
        }
        assertEquals("b", f.repo.saved.focusedTileId)
        compose.runOnUiThread { popups().palette = false }
        frame()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aFailedOrInterruptedFocusRequestLeavesThePaletteClosed() = withDrawer {
        runBlocking { assertTrue(f.owner.focus("b").await()) }
        frame()
        // Not if the focus can't be saved, nor once something else opened over the desktop or
        // it hid meanwhile.
        compose.runOnUiThread {
            f.repo.writeFailure = java.io.IOException("Focus disk full")
            popups().commands("a")
        }
        compose.waitUntil(2_000) {
            frame()
            f.owner.state.value.error != null
        }
        assertFalse(compose.runOnUiThread { popups().palette })
        fun held(tile: String, meanwhile: () -> Unit) {
            compose.runOnUiThread {
                f.repo.gateOnWrite = f.repo.writes + 1
                f.repo.writeGate = CompletableDeferred()
                popups().commands(tile)
                meanwhile()
                f.repo.writeGate!!.complete(Unit)
            }
            compose.waitUntil(2_000) {
                frame()
                f.repo.saved.focusedTileId == tile
            }
            frame()
            assertFalse(compose.runOnUiThread { popups().palette })
        }
        compose.runOnUiThread { f.repo.writeFailure = null }
        held("a") { popups().labeling = "a" }
        compose.runOnUiThread { popups().labeling = null }
        held("b") { view.shown = false }
        compose.runOnUiThread { view.shown = true }
        runBlocking { assertTrue(f.owner.focus("a").await()) }
        frame()
        assertNull(compose.runOnUiThread { view.scene.value.error })
        // One for a tile that has gone opens nothing, and asks for no focus that would fail.
        compose.runOnUiThread { popups().commands("gone") }
        frame()
        assertFalse(compose.runOnUiThread { popups().palette })
        assertNull(f.owner.state.value.error)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theLabelEditorStaysWithItsTileAcrossCameraMoves() = withDrawer {
        tap(20f, 12f)
        compose.onNodeWithTag("Label tile a").performClick()
        // The desktop changing under it (a camera move) leaves the dialog of a tile that's
        // still there open.
        runBlocking {
            assertTrue(f.owner.setViewport(DesktopViewport(0f, 0f, 1.25f)).await())
        }
        frame()
        assertEquals("a", compose.runOnUiThread { popups().labeling })
        runBlocking { assertTrue(f.owner.setViewport(DesktopViewport()).await()) }
        frame()
        compose.onNodeWithTag("Tile label").performTextReplacement("logs")
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(2_000) {
            frame()
            f.repo.saved.tiles.first { it.id == "a" }.label == "logs"
        }
        assertNull(compose.runOnUiThread { popups().labeling })
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun closingATileDismissesItsMenuOrLabelEditor() = withDrawer {
        // b's chip, unfocused, acts at once.
        tap(240f, 12f)
        compose.onNodeWithTag("Close tile b").performClick()
        compose.waitUntil(2_000) {
            frame()
            f.repo.saved.tiles.none { it.id == "b" }
        }
        // c, with no terminal, offers no windows; its menu closes when it goes.
        tap(250f, 262f)
        compose.onNodeWithTag("Label tile c").assertExists()
        compose
            .onAllNodes(
                hasTestTag("Choose tmux window 2") or
                    hasTestTag("Choose tmux window 92") or
                    hasTestTag("New window c"),
            )
            .assertCountEquals(0)
        runBlocking { assertTrue(f.owner.closeTile("c").await()) }
        frame()
        assertNull(compose.runOnUiThread { popups().menu })
        // So does d's label dialog.
        tap(70f, 262f)
        compose.onNodeWithTag("Label tile d").performClick()
        compose.onNodeWithTag("Tile label").assertExists()
        runBlocking { assertTrue(f.owner.closeTile("d").await()) }
        frame()
        assertNull(compose.runOnUiThread { popups().labeling })
        compose.onNodeWithTag("Tile label").assertDoesNotExist()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun exitClosesTheTileMenuAndKeepsTheRetryDrawerAvailable() = withDrawer {
        // And a's menu once an exit starts.
        tap(20f, 12f)
        compose.onNodeWithTag("Close tile a").assertExists()

        // Exiting: no gestures (a tap focuses nothing), but the drawer still opens, for Retry
        // Exit.
        compose.runOnUiThread {
            f.repo.gateOnWrite = f.repo.writes + 1
            f.repo.writeGate = CompletableDeferred()
            f.owner.exit()
        }
        compose.waitUntil(2_000) {
            frame()
            f.owner.state.value.exiting
        }
        assertNull(compose.runOnUiThread { popups().menu })
        // A New window or Commands… that lands as the exit starts makes or opens nothing.
        compose.runOnUiThread { popups().commands("a") }
        assertFalse(compose.runOnUiThread { popups().palette })
        compose.runOnUiThread { popups().newWindow("a") }
        frame()
        assertEquals(emptyList<String>(), created)
        // Nor does it ask for one: no alert follows.
        frame()
        assertNull(compose.runOnUiThread { view.scene.value.error })
        compose.onNodeWithTag("Close tile a").assertDoesNotExist()
        val focused = f.repo.saved.focusedTileId
        tap(300f, 280f)
        assertEquals(focused, f.repo.saved.focusedTileId)
        // By the edge itself: while exiting, the desktop takes only that gesture.
        swipeDrawerOpen()
        compose.onNodeWithText("Retry Exit").performScrollTo().performClick()
        compose.runOnUiThread { f.repo.writeGate!!.complete(Unit) }
    }

    private fun withDrawer(block: Drawer.() -> Unit) {
        val drawer = Drawer()
        try {
            drawer.mount()
            drawer.block()
        } finally {
            drawer.close()
        }
    }

    private inner class Drawer {
        // A and B have live sessions. C and D have lost their host and have no terminal.
        private val saved =
            desktopCollection().let { c ->
                c.copy(
                    tiles =
                        c.tiles +
                            c.tiles[1].copy(
                                id = "c",
                                hostId = alpha.id,
                                hostFingerprint = alpha.connectionFingerprint(),
                                bounds = TileRect(240f, 250f, 160f, 120f),
                            ) +
                            c.tiles[1].copy(
                                id = "d",
                                hostId = alpha.id,
                                hostFingerprint = alpha.connectionFingerprint(),
                                sessionId = 44u,
                                windowId = 9u,
                                bounds = TileRect(60f, 250f, 160f, 120f),
                            ),
                )
            }
        val f =
            SavedWorkspaceFixture(
                saved,
                native = true,
                transformSnapshot = { screen ->
                    screen.copy(
                        sessionName = "main",
                        windows =
                            screen.windows.map { it.copy(name = "Editor") } +
                                screen.windows
                                    .single()
                                    .copy(
                                        id = 92u,
                                        name = "",
                                        active = false,
                                        panes =
                                            screen.windows.single().panes.map {
                                                it.copy(id = 109u, title = "Build shell")
                                            },
                                    ),
                    )
                },
            )
        lateinit var view: DesktopView
        val asked = mutableListOf<String>()
        // A tile menu's New window; tmux "makes" window 2 here, which a's catalog already lists.
        val created = mutableListOf<String>()
        val creation = CompletableDeferred<Unit>()
        private val targets =
            object : TmuxTargetService {
                override suspend fun newSession(host: SavedHost, name: String): CreatedWindow =
                    error("unused")

                override suspend fun newWindow(
                    host: SavedHost,
                    session: SessionSummary,
                    name: String,
                ): CreatedWindow {
                    created += "${session.id} '$name'"
                    creation.await()
                    return CreatedWindow(session, WindowSummary(2u, 0u, "", false))
                }
            }

        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }

        fun touch(action: Int, vararg fingers: Triple<Int, Float, Float>, index: Int = 0) =
            touchView(view, action, *fingers, index = index)

        fun popups() = view.popups

        fun drawerOpen() = compose.runOnUiThread { popups().drawer.open }

        fun tap(x: Float, y: Float) {
            tap(view, x, y)
            frame()
        }

        // Held at the left edge below the tiles, then dragged out and released.
        fun swipeDrawerOpen() {
            frame()
            touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 5f, 280f))
            idle(350)
            touch(android.view.MotionEvent.ACTION_MOVE, Triple(0, 250f, 280f))
            touch(android.view.MotionEvent.ACTION_UP, Triple(0, 250f, 280f))
            frame()
            compose.waitForIdle()
        }

        fun openDrawer() {
            compose.runOnUiThread { popups().drawer.open = true }
            compose.waitForIdle()
        }

        fun chooseBuildWindow() {
            tap(20f, 12f)
            compose.onNodeWithTag("Choose tmux window 92").performClick()
            compose.waitUntil(2_000) {
                frame()
                f.owner.controller("a")?.binding?.value?.windowId == 92uL
            }
        }

        fun mount() {
            compose.runOnUiThread {
                view =
                    testDesktopView(
                            activity.get(),
                            f.owner,
                            TilePicker(
                                RuntimeEnvironment.getApplication().resources,
                                f.owner,
                                targets,
                                CoroutineScope(SupervisorJob() + Dispatchers.Main),
                            ),
                            panels = desktopTestPanels,
                        )
                        .apply {
                            routes =
                                object : DesktopRoutes {
                                    override fun connections() {
                                        asked += "connections"
                                    }

                                    override fun settings() {
                                        asked += "settings"
                                    }

                                    override fun chooseSession(tile: SavedTile) {
                                        asked += "choose ${tile.id}"
                                    }

                                    override fun hostSettings(hostId: String) {
                                        asked += "host keys $hostId"
                                    }
                                }
                        }
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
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
        }

        fun close() {
            compose.runOnIdle {
                if (::view.isInitialized) view.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theEmptyDesktopOpensTheDrawerByAHoldOrByItsTarget() {
        // Tiles a (focused) at 0..180 and b at 220..400, 240 high, on a 400 by 302 desktop: the
        // empty desktop is the
        // gap between them and the strip below them. The target takes a touch within 36 px.
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        fun touch(
            action: Int,
            vararg fingers: Triple<Int, Float, Float>,
            index: Int = 0,
            tool: Int = android.view.MotionEvent.TOOL_TYPE_FINGER,
        ) = touchView(view!!, action, *fingers, index = index, tool = tool)
        fun tap(x: Float, y: Float, tool: Int = android.view.MotionEvent.TOOL_TYPE_FINGER) {
            tap(view!!, x, y, tool)
            frame()
        }
        fun target() = compose.runOnUiThread { view!!.shownMenuTarget() }
        fun drawerOpen() = compose.runOnUiThread { view!!.popups.drawer.open }
        fun closeDrawer() {
            compose.runOnUiThread { view!!.popups.drawer.open = false }
            frame()
        }
        fun focused() = f.repo.saved.focusedTileId
        fun settle(check: () -> Boolean) =
            compose.waitUntil(2_000) {
                frame()
                check()
            }
        fun home() {
            runBlocking { assertTrue(f.owner.setViewport(DesktopViewport(), true).await()) }
            frame()
        }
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
            assertEquals(null to false, target())

            // A finger held still on the empty desktop opens the drawer, keeping focus; its lift
            // does nothing more.
            val longPress = android.view.ViewConfiguration.getLongPressTimeout().toLong()
            touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 200f, 120f))
            idle(longPress - 50)
            assertFalse("not before the long-press timeout", drawerOpen())
            idle(100)
            assertTrue(drawerOpen())
            touch(android.view.MotionEvent.ACTION_UP, Triple(0, 200f, 120f))
            frame()
            assertEquals("a", focused())
            assertEquals(null to false, target())
            closeDrawer()
            // With a's selection showing, its bar leaves the rest of the desktop to touch: a hold
            // there opens the drawer too.
            val emulator = compose.runOnUiThread {
                f.owner.controller("a")!!.frame.value!!.panes.single().engine.emulator.value!!
            }
            // (In the pane's middle, clear of the left edge's zone.)
            compose.runOnUiThread {
                emulator.writeInput("\u001b[2J\u001b[5;40Hhello world".encodeToByteArray())
            }
            compose.waitUntil(2_000) {
                frame()
                emulator.visibleTextForTesting().contains("hello world")
            }
            val pane = compose.runOnUiThread { view!!.terminalPanes().single() }
            val word =
                Triple(0, pane.left + 41.5f * pane.cellWidth, pane.top + 4.5f * pane.cellHeight)
            touch(android.view.MotionEvent.ACTION_DOWN, word)
            idle(longPress + 50)
            touch(android.view.MotionEvent.ACTION_UP, word)
            frame()
            assertNotNull(compose.runOnUiThread { view!!.popups.selection })
            // (Once the bar's view has laid out, as a device's has long before the next touch;
            // above the bar, which lies
            // over the gap between the tiles, as the extra keys take the strip below them.)
            compose.waitForIdle()
            touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 200f, 40f))
            idle(longPress + 50)
            assertTrue(drawerOpen())
            touch(android.view.MotionEvent.ACTION_UP, Triple(0, 200f, 40f))
            frame()
            assertEquals("a", focused())
            closeDrawer()
            // A popup that opens during the hold (a host's key prompt, say; here a link's) ends it.
            touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 200f, 40f))
            idle(100)
            compose.runOnUiThread { view!!.popups.link = "https://example.com" }
            idle(longPress)
            assertFalse(drawerOpen())
            touch(android.view.MotionEvent.ACTION_CANCEL, Triple(0, 200f, 40f))
            compose.runOnUiThread { view!!.popups.link = null }
            frame()
            // Nor does a second finger's hold, which is the desktop's.
            touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 200f, 120f))
            touch(
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 200f, 120f),
                Triple(1, 200f, 250f),
                index = 1,
            )
            idle(800)
            assertFalse(drawerOpen())
            touch(
                android.view.MotionEvent.ACTION_POINTER_UP,
                Triple(0, 200f, 120f),
                Triple(1, 200f, 250f),
                index = 1,
            )
            touch(android.view.MotionEvent.ACTION_UP, Triple(0, 200f, 120f))
            frame()
            home()

            // With a tile focused, a tap there only clears focus: no target. Then, with nothing
            // focused, a tap shows it.
            tap(200f, 120f)
            settle { focused() == null }
            assertEquals(null to false, target())
            tap(200f, 120f)
            assertEquals((200f to 120f) to true, target())
            // The desktop drawing again for anything else (here the hosts' list changing) leaves it
            // where it is.
            compose.runOnUiThread {
                f.catalog.value = f.catalog.value.copy(hosts = f.catalog.value.hosts.reversed())
            }
            frame()
            assertEquals((200f to 120f) to true, target())
            // A tap on it opens the drawer, over b's edge too (b isn't focused); the target swells
            // and goes.
            tap(225f, 120f)
            assertTrue(drawerOpen())
            assertNull(target().first)
            idle(400)
            assertEquals(null to false, target())
            assertNull("the tap was the target's, not b's", focused())
            closeDrawer()
            // A hold on it opens the drawer as well, and it swells and goes; over b's edge too, at
            // the hold, not focusing b.
            for (x in listOf(200f, 225f)) {
                tap(200f, 120f)
                touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, x, 120f))
                idle(longPress + 50)
                assertTrue(drawerOpen())
                assertNull(target().first)
                touch(android.view.MotionEvent.ACTION_UP, Triple(0, x, 120f))
                frame()
                idle(400)
                assertEquals(null to false, target())
                assertNull(focused())
                closeDrawer()
            }
            // A cancel on it (the system taking the touch) dismisses it, with no menu.
            tap(200f, 120f)
            touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 200f, 120f))
            touch(android.view.MotionEvent.ACTION_CANCEL, Triple(0, 200f, 120f))
            frame()
            assertNull(target().first)
            assertFalse(drawerOpen())

            // A tap elsewhere on the empty desktop moves it there; a tap on a tile dismisses it,
            // and is the tile's.
            tap(200f, 120f)
            tap(300f, 260f)
            assertEquals((300f to 260f) to true, target())
            tap(300f, 100f)
            assertNull(target().first)
            settle { focused() == "b" }
            idle(400)
            assertFalse(target().second)

            // Untouched, it goes after five seconds, and then nothing is left running. With the
            // system's animations off it
            // shows still. (While it shimmers the looper never idles, so this test's own calls
            // would move the clock.)
            fun animations(scale: Float) {
                android.animation.ValueAnimator::class
                    .java
                    .getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
                    .invoke(null, scale)
            }
            tap(200f, 120f)
            settle { focused() == null }
            animations(0f)
            tap(200f, 120f)
            // Still, nothing keeps running for it but its time.
            val shownAt = compose.runOnUiThread { android.os.SystemClock.uptimeMillis() }
            idle(1_000)
            assertTrue(
                compose.runOnUiThread {
                    shadowOf(Looper.getMainLooper()).nextScheduledTaskTime.toMillis()
                } >= shownAt + 4_500,
            )
            idle(3_800)
            assertEquals((200f to 120f) to true, target())
            idle(300)
            assertEquals(null to false, target())
            animations(1f)
            idle(20_000)
            assertEquals(
                Duration.ZERO,
                compose.runOnUiThread { shadowOf(Looper.getMainLooper()).nextScheduledTaskTime },
            )

            // A drag from the target pans the desktop and dismisses it, with no menu.
            tap(200f, 120f)
            touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 200f, 120f))
            touch(android.view.MotionEvent.ACTION_MOVE, Triple(0, 200f, 160f))
            touch(android.view.MotionEvent.ACTION_MOVE, Triple(0, 200f, 200f))
            touch(android.view.MotionEvent.ACTION_UP, Triple(0, 200f, 200f))
            settle { f.repo.saved.viewport != DesktopViewport() }
            assertFalse(drawerOpen())
            assertNull(target().first)
            home()

            // A quick tap-and-drag down on the empty desktop (unfocused) zooms the camera and
            // dismisses the menu target without opening the drawer; a quick double-tap without
            // dragging still opens the drawer. (Turn off shimmer animation while timing the
            // double-tap gap so Robolectric's looper does not fast-forward past doubleTapTimeout.)
            animations(0f)
            tap(200f, 120f)
            assertEquals((200f to 120f) to true, target())
            idle(100)
            touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 200f, 120f))
            touch(android.view.MotionEvent.ACTION_MOVE, Triple(0, 200f, 220f))
            touch(android.view.MotionEvent.ACTION_UP, Triple(0, 200f, 220f))
            settle { (f.repo.saved.viewport?.zoom ?: 1f) > 1.2f }
            assertFalse(drawerOpen())
            assertNull(target().first)
            home()
            tap(200f, 120f)
            idle(100)
            tap(200f, 120f)
            assertTrue("quick double tap on target still opens drawer", drawerOpen())
            closeDrawer()
            animations(1f)

            // With a tile focused, a tap clears focus and a drag from the same point pans, at once.
            runBlocking { assertTrue(f.owner.focus("a").await()) }
            frame()
            tap(200f, 120f)
            touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 200f, 120f))
            touch(android.view.MotionEvent.ACTION_MOVE, Triple(0, 200f, 160f))
            touch(android.view.MotionEvent.ACTION_MOVE, Triple(0, 200f, 200f))
            touch(android.view.MotionEvent.ACTION_UP, Triple(0, 200f, 200f))
            settle { f.repo.saved.viewport != DesktopViewport() }
            assertNull(focused())
            assertFalse(drawerOpen())
            assertEquals(null to false, target())
            home()

            // A mouse's click shows nothing, and its press opens nothing (as at the edge).
            tap(200f, 120f, tool = android.view.MotionEvent.TOOL_TYPE_MOUSE)
            assertEquals(null to false, target())
            touch(
                android.view.MotionEvent.ACTION_DOWN,
                Triple(0, 200f, 120f),
                tool = android.view.MotionEvent.TOOL_TYPE_MOUSE,
            )
            idle(800)
            assertFalse(drawerOpen())
            touch(
                android.view.MotionEvent.ACTION_UP,
                Triple(0, 200f, 120f),
                tool = android.view.MotionEvent.TOOL_TYPE_MOUSE,
            )
            frame()

            // A hold at the left edge stays the edge's, on the target too: it peeks, and the drawer
            // opens only by its drag.
            // The target goes as it peeks.
            tap(5f, 280f)
            assertEquals((5f to 280f) to true, target())
            touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 5f, 280f))
            idle(800)
            assertEquals(
                true to false,
                compose.runOnUiThread { view!!.popups.drawer.claimed to view!!.popups.drawer.open },
            )
            assertNull(target().first)
            touch(android.view.MotionEvent.ACTION_MOVE, Triple(0, 250f, 280f))
            touch(android.view.MotionEvent.ACTION_UP, Triple(0, 250f, 280f))
            frame()
            assertTrue(drawerOpen())
            closeDrawer()

            // A focus from elsewhere, or the drawer opened by its action: the target goes.
            tap(200f, 120f)
            runBlocking { assertTrue(f.owner.focus("a").await()) }
            frame()
            assertNull(target().first)
            runBlocking { assertTrue(f.owner.clearFocus().await()) }
            frame()
            tap(200f, 120f)
            compose.runOnUiThread { view!!.popups.drawer.open = true }
            frame()
            assertNull(target().first)
            closeDrawer()

            // Hidden: the target goes.
            tap(200f, 120f)
            compose.runOnUiThread { view!!.shown = false }
            frame()
            assertNull(target().first)
            compose.runOnUiThread { view!!.shown = true }
            frame()

            // Detached while it shows and a finger holds on it: both go at once.
            runBlocking { f.owner.clearFocus().await() }
            frame()
            tap(200f, 120f)
            assertEquals((200f to 120f) to true, target())
            touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 200f, 120f))
            compose.runOnUiThread { (view!!.parent as android.view.ViewGroup).removeView(view) }
            assertEquals(null to false, target())
            idle(1_000)
            assertFalse(drawerOpen())
        } finally {
            android.animation.ValueAnimator::class
                .java
                .getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
                .invoke(null, 1f)
            compose.runOnUiThread {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }
}

/**
 * Where the menu target shows, or null, and whether its view still shows, which it does while it
 * animates away.
 */
private fun DesktopView.shownMenuTarget(): Pair<Pair<Float, Float>?, Boolean> =
    holder.menuTarget.at to
        (0 until childCount)
            .map(::getChildAt)
            .filterIsInstance<DesktopMenuTargetView>()
            .single()
            .showing
