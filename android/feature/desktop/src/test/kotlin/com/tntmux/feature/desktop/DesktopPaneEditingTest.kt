package com.tntmux.feature.desktop

import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.size
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.height
import androidx.compose.ui.test.left
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.top
import androidx.compose.ui.test.width
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.terminal.gl.TerminalGlFill
import com.tntmux.terminal.termlib.chromeForTesting
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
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
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class DesktopPaneEditingTest : DesktopComposeHostTest() {
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDesktopsPaneEditsResizeAndRearrangeItsPanes() {
        // Pane edits on the desktop, started from the drawer: a divider moves by its buttons or a
        // drag, and panes swap
        // by their buttons or a drag. Back, a camera move, or a focus change ends an edit. Tile a
        // (focused) is split
        // into panes 7 and 8 by divider 1 (with an unavailable one), at zoom 2 on an 800 by 600
        // desktop.
        val saved = desktopCollection().copy(viewport = DesktopViewport(0f, 0f, 2f))
        val f =
            SavedWorkspaceFixture(
                saved,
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
                                    dividers =
                                        listOf(
                                            com.tntmux.ffi.PaneDivider(
                                                0u,
                                                true,
                                                39u,
                                                0u,
                                                24u,
                                                true,
                                            ),
                                            com.tntmux.ffi.PaneDivider(
                                                1u,
                                                false,
                                                0u,
                                                10u,
                                                39u,
                                                false,
                                            ),
                                        ),
                                )
                            },
                    )
                },
            )
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        fun touch(action: Int, x: Float, y: Float) = touchView(view!!, action, Triple(0, x, y))
        fun fills(color: Int) =
            compose
                .runOnUiThread { view!!.glView.chromeForTesting().layers.flatMap { it.over } }
                .filterIsInstance<TerminalGlFill>()
                .filter { it.color == color }
        fun drawer(action: String) {
            compose.runOnUiThread { view!!.popups.drawer.open = true }
            compose.onNodeWithText(action).performScrollTo().performClick()
            frame()
        }
        fun notice(text: String) = compose.runOnUiThread {
            view!!.scene.value.tiles["a"]?.notices.orEmpty().any { it.text == text }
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
            compose.runOnUiThread {
                assertTrue(view!!.popups.model.canResize && view!!.popups.model.canRearrange)
            }
            val terminalTop = compose.runOnUiThread { view!!.terminalPanes().first().top }
            // (Tile b's border is gray too.)
            val grays = fills(DesktopColors.GRAY).size

            // Resizing: its buttons take a row above the terminal, 48 dp lower now; divider 1 is
            // picked (yellow), and the unavailable one is gray, with its button off.
            drawer("Resize panes")
            assertEquals(PaneEditMode.RESIZE, a.paneEditMode.value)
            // Its menu's Commands… waits meanwhile: the palette would have nothing of the tile's to
            // list.
            compose.runOnUiThread {
                view!!.popups.menu = TileMenuAt("a", "a", PixelRect(0, 0, 40, 20), "host")
            }
            compose.onNodeWithTag("Commands a").assertIsNotEnabled()
            compose.onNodeWithTag("Bigger text a").assertIsEnabled()
            compose.runOnUiThread { view!!.popups.menu = null }
            frame()
            // The edit's terminal area: its grid's corner and its cell size.
            val (left, top, cw, ch) =
                compose.runOnUiThread {
                    val edited = view!!.scene.value.tiles.getValue("a")
                    assertTrue(edited.editing)
                    listOf(
                        edited.content.left.toFloat(),
                        edited.content.top.toFloat(),
                        edited.panes!!.cellWidth,
                        edited.panes!!.cellHeight,
                    )
                }
            assertEquals(terminalTop + 48f, top)
            compose.onNodeWithContentDescription("Select divider 2").assertIsNotEnabled()
            compose.onNodeWithContentDescription("Select divider 1").performClick()
            assertEquals(1, fills(DesktopColors.YELLOW).size)
            assertEquals(grays + 1, fills(DesktopColors.GRAY).size)
            // A step moves it a cell; while that is pending the steps wait and "Updating panes…"
            // shows.
            val gate = CompletableDeferred<Unit>()
            compose.runOnUiThread { connection.dividerGate = gate }
            compose.onNodeWithContentDescription("Right one cell").performClick()
            frame()
            compose.onNodeWithContentDescription("Right one cell").assertIsNotEnabled()
            assertTrue(notice("Updating panes…"))
            // (Its divider takes no drag meanwhile: its line stays.)
            val line = fills(DesktopColors.YELLOW).single().left
            touch(android.view.MotionEvent.ACTION_DOWN, left + 39.5f * cw, top + 5f * ch)
            touch(android.view.MotionEvent.ACTION_MOVE, left + 44.5f * cw, top + 5f * ch)
            frame()
            assertEquals(line, fills(DesktopColors.YELLOW).single().left)
            touch(android.view.MotionEvent.ACTION_UP, left + 44.5f * cw, top + 5f * ch)
            compose.runOnUiThread { gate.complete(Unit) }
            compose.waitUntil(2_000) {
                frame()
                !a.paneEditUpdate.value.pending
            }
            assertEquals(listOf(Triple(2uL, 0u, 1)), connection.dividerRequests)
            // A drag on the divider moves its line by whole cells as a preview; the lift commits.
            val (dx, dy) = left + 39.5f * cw to top + 5f * ch
            touch(android.view.MotionEvent.ACTION_DOWN, dx, dy)
            touch(android.view.MotionEvent.ACTION_MOVE, dx + 3 * cw + 1f, dy)
            frame()
            assertEquals(
                kotlin.math.round(left + 42.5f * cw - 1.5f).toInt(),
                fills(DesktopColors.YELLOW).single().left,
            )
            touch(android.view.MotionEvent.ACTION_UP, dx + 3 * cw + 1f, dy)
            compose.waitUntil(2_000) {
                frame()
                connection.dividerRequests.size == 2 && !a.paneEditUpdate.value.pending
            }
            assertEquals(Triple(2uL, 0u, 3), connection.dividerRequests.last())
            // A failure shows, and stays after Done resizing.
            compose.runOnUiThread { connection.dividerUnsupported = true }
            compose.onNodeWithContentDescription("Right one cell").performClick()
            compose.waitUntil(2_000) {
                frame()
                notice("Pane edit failed: Divider resizing is unavailable")
            }
            // (Its notice below the row of buttons, with the terminal.)
            compose.runOnUiThread {
                assertTrue(view!!.painted.tiles.getValue("a").covers.all { it.top >= top })
            }
            compose.runOnUiThread { connection.dividerUnsupported = false }
            // Back with the drawer open closes the drawer first; a panel over the desktop hides the
            // row of buttons.
            compose.runOnUiThread { view!!.popups.drawer.open = true }
            frame()
            compose.runOnIdle { activity.get().onBackPressedDispatcher.onBackPressed() }
            frame()
            compose.runOnUiThread { assertFalse(view!!.popups.drawer.open) }
            assertEquals(PaneEditMode.RESIZE, a.paneEditMode.value)
            compose.runOnUiThread { view!!.popups.keyEditor = true }
            frame()
            compose.runOnUiThread { assertNull(view!!.popups.paneEdit) }
            compose.runOnUiThread { view!!.popups.keyEditor = false }
            frame()
            compose.runOnUiThread { assertNotNull(view!!.popups.paneEdit) }
            drawer("Done resizing")
            assertEquals(PaneEditMode.NONE, a.paneEditMode.value)
            assertTrue(notice("Pane edit failed: Divider resizing is unavailable"))
            compose.runOnUiThread { assertNull(view!!.popups.paneEdit) }

            // Rearranging: Resize panes waits; panes picked by their buttons are outlined (the
            // source cyan, the destination
            // yellow), and Swap swaps them.
            drawer("Rearrange panes")
            assertEquals(PaneEditMode.REARRANGE, a.paneEditMode.value)
            compose.runOnUiThread { assertFalse(view!!.popups.model.canResize) }
            compose.onNodeWithTag("Source pane %7").performScrollTo().performClick()
            compose.onNodeWithTag("Destination pane %8").performScrollTo().performClick()
            frame()
            assertEquals(4, fills(DesktopColors.CYAN).size)
            assertEquals(4, fills(DesktopColors.YELLOW).size)
            compose.onNodeWithText("Swap").performScrollTo().performClick()
            compose.waitUntil(2_000) {
                frame()
                connection.swaps.requests.size == 1 && !a.paneEditUpdate.value.pending
            }
            assertEquals(Triple(2uL, 7uL, 8uL), connection.swaps.requests.single())
            assertTrue(fills(DesktopColors.CYAN).isEmpty())
            // A drag from pane 8 onto pane 7 picks them as it goes and swaps them on the lift.
            touch(android.view.MotionEvent.ACTION_DOWN, left + 60f * cw, top + 5f * ch)
            touch(android.view.MotionEvent.ACTION_MOVE, left + 10f * cw, top + 5f * ch)
            frame()
            assertEquals(4, fills(DesktopColors.CYAN).size)
            touch(android.view.MotionEvent.ACTION_UP, left + 10f * cw, top + 5f * ch)
            compose.waitUntil(2_000) {
                frame()
                connection.swaps.requests.size == 2 && !a.paneEditUpdate.value.pending
            }
            assertEquals(Triple(2uL, 8uL, 7uL), connection.swaps.requests.last())
            // A tap on its title is the title's, not the edit's.
            compose
                .runOnUiThread {
                    view!!.scene.value.layout!!.tiles.single { it.tile.id == "a" }.rect
                }
                .let { r ->
                    touch(android.view.MotionEvent.ACTION_DOWN, r.left + r.width / 2f, r.top + 6f)
                    touch(android.view.MotionEvent.ACTION_UP, r.left + r.width / 2f, r.top + 6f)
                }
            frame()
            assertEquals(2, connection.swaps.requests.size)
            assertEquals(PaneEditMode.REARRANGE, a.paneEditMode.value)
            // Nor does a drag that starts off the panes (on the divider between them) or ends off
            // them (below the tile).
            touch(android.view.MotionEvent.ACTION_DOWN, left + 39.5f * cw, top + 5f * ch)
            touch(android.view.MotionEvent.ACTION_MOVE, left + 10f * cw, top + 5f * ch)
            touch(android.view.MotionEvent.ACTION_UP, left + 10f * cw, top + 5f * ch)
            frame()
            // (One that crossed pane 7 on its way off the tile drops it as the destination.)
            touch(android.view.MotionEvent.ACTION_DOWN, left + 60f * cw, top + 5f * ch)
            touch(android.view.MotionEvent.ACTION_MOVE, left + 10f * cw, top + 5f * ch)
            frame()
            assertEquals(4, fills(DesktopColors.YELLOW).size)
            touch(android.view.MotionEvent.ACTION_MOVE, left + 10f * cw, top + 100f * ch)
            frame()
            assertEquals(0, fills(DesktopColors.YELLOW).size)
            // (Off the tile on every side: no pane there.)
            touch(android.view.MotionEvent.ACTION_MOVE, left - 20f, top + 5f * ch)
            touch(android.view.MotionEvent.ACTION_MOVE, left + 10f * cw, top - 20f)
            touch(android.view.MotionEvent.ACTION_MOVE, left + 1000f * cw, top + 5f * ch)
            frame()
            assertEquals(0, fills(DesktopColors.YELLOW).size)
            touch(android.view.MotionEvent.ACTION_UP, left + 1000f * cw, top + 5f * ch)
            frame()
            assertEquals(2, connection.swaps.requests.size)
            // A tap on a pane picks nothing, and a second finger cancels a drag.
            touch(android.view.MotionEvent.ACTION_DOWN, left + 60f * cw, top + 5f * ch)
            touch(android.view.MotionEvent.ACTION_UP, left + 60f * cw, top + 5f * ch)
            frame()
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_DOWN,
                Triple(0, left + 60f * cw, top + 5f * ch),
            )
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_MOVE,
                Triple(0, left + 10f * cw, top + 5f * ch),
            )
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, left + 10f * cw, top + 5f * ch),
                Triple(1, left + 20f * cw, top + 5f * ch),
                index = 1,
            )
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_POINTER_UP,
                Triple(0, left + 10f * cw, top + 5f * ch),
                Triple(1, left + 20f * cw, top + 5f * ch),
                index = 1,
            )
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_UP,
                Triple(0, left + 10f * cw, top + 5f * ch),
            )
            frame()
            assertEquals(2, connection.swaps.requests.size)
            assertEquals(0, fills(DesktopColors.YELLOW).size)
            assertEquals(PaneEditMode.REARRANGE, a.paneEditMode.value)
            // Back ends it.
            compose.runOnIdle { activity.get().onBackPressedDispatcher.onBackPressed() }
            frame()
            assertEquals(PaneEditMode.NONE, a.paneEditMode.value)
            compose.runOnUiThread { assertNull(view!!.popups.paneEdit) }

            // Hiding the desktop, the camera moving, or the focus going to another tile ends an
            // edit.
            drawer("Resize panes")
            assertEquals(PaneEditMode.RESIZE, a.paneEditMode.value)
            compose.runOnUiThread { view!!.shown = false }
            frame()
            compose.runOnUiThread { assertNull(view!!.popups.paneEdit) }
            compose.runOnUiThread { view!!.shown = true }
            frame()
            assertEquals(PaneEditMode.NONE, a.paneEditMode.value)
            // Three fingers taking the desktop end it as the view starts to move (once the drawer's
            // scrim has gone).
            drawer("Resize panes")
            assertEquals(PaneEditMode.RESIZE, a.paneEditMode.value)
            compose.waitForIdle()
            val fingers =
                listOf(Triple(0, 300f, 300f), Triple(1, 350f, 300f), Triple(2, 400f, 300f))
            touchView(view!!, android.view.MotionEvent.ACTION_DOWN, fingers[0])
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                fingers[0],
                fingers[1],
                index = 1,
            )
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                *fingers.toTypedArray(),
                index = 2,
            )
            frame()
            assertEquals(PaneEditMode.NONE, a.paneEditMode.value)
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_POINTER_UP,
                *fingers.toTypedArray(),
                index = 2,
            )
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_POINTER_UP,
                fingers[0],
                fingers[1],
                index = 1,
            )
            touchView(view!!, android.view.MotionEvent.ACTION_UP, fingers[0])
            frame()
            drawer("Resize panes")
            assertEquals(PaneEditMode.RESIZE, a.paneEditMode.value)
            runBlocking {
                assertTrue(f.owner.setViewport(DesktopViewport(0f, 0f, 1.5f)).await())
            }
            frame()
            assertEquals(PaneEditMode.NONE, a.paneEditMode.value)
            drawer("Rearrange panes")
            assertEquals(PaneEditMode.REARRANGE, a.paneEditMode.value)
            runBlocking { assertTrue(f.owner.focus("b").await()) }
            frame()
            assertEquals(PaneEditMode.NONE, a.paneEditMode.value)
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }
}
