package com.tntmux.feature.desktop

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.view.ViewCompat
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.TileRect
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.testing.writeOutput
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.programs.PaneFacts
import com.tntmux.terminal.gl.TerminalGlFill
import com.tntmux.terminal.gl.TerminalGlSelectionTouch
import com.tntmux.terminal.termlib.chromeForTesting
import com.tntmux.terminal.termlib.shownTextForTesting
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.round
import kotlinx.coroutines.runBlocking
import org.connectbot.terminal.ScrollController
import org.connectbot.terminal.TerminalEmulator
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

/**
 * The desktop's terminals select as upstream termlib's Terminal does: a held finger selects from
 * its character and extends the selection as it moves, a double tap selects a word, handles drag
 * its ends, and a tap clears it. The toolbar copies, pastes, and (⋮) selects all, shares, and
 * cycles the mode. Each case starts with tile a focused at zoom 2 on an 800 by 600 desktop, its
 * terminal showing "hello world foo" above "second line here" ([Selecting]).
 *
 * [SelectionGeometryTest] places the highlight, the handles and the toolbar, [DesktopSceneTest]
 * places the selection on its pane, [SelectionHandleTouchTest] drags a handle, and
 * [TileTerminalTouchTest] and [TerminalTouchActsTest] read the touches that select.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class DesktopSelectionTest : DesktopComposeHostTest() {
    @Test
    fun aHeldFingerSelectsFromItsCharacterAndCopyCopiesTheSelection() = selecting {
        // termlib's long press: "o" of "world"; the toolbar waits for the lift.
        hold(7.5f, 0.5f)
        assertEquals("o", selected())
        assertNull(toolbar())
        assertEquals("no handles while the finger extends it", null to null, handles())
        // Moving, it extends the selection character by character; dragging into the left-edge
        // band reaches column 0 smoothly without crossing the viewport middle.
        val (x2, y2) = at(10.5f, 1.5f)
        touch(MotionEvent.ACTION_MOVE, x2, y2)
        frame()
        assertEquals("orld foo\nsecond line", selected())
        val (x3, y3) = at(1.5f, 0.5f)
        touch(MotionEvent.ACTION_MOVE, x3, y3)
        frame()
        assertEquals("hello wo", selected())
        touch(MotionEvent.ACTION_UP, x3, y3)
        frame()
        assertNotNull(toolbar())
        assertNotNull(handles().first)
        assertNotNull(handles().second)
        // Copy copies it and clears it.
        compose.onNodeWithContentDescription("Copy").performClick()
        frame()
        assertEquals("hello wo", copied())
        assertNull(selected())
        assertNull(toolbar())
    }

    @Test
    fun aCancelledTouchEndsItsSelectionAsALiftDoes() = selecting {
        // The touch the system takes back leaves the selection where it is, with its toolbar,
        // whose Copy copies it.
        hold(7.5f, 0.5f)
        val (x, y) = at(9.5f, 0.5f)
        touch(MotionEvent.ACTION_MOVE, x, y)
        frame()
        assertEquals("orl", selected())
        touch(MotionEvent.ACTION_CANCEL, x, y)
        frame()
        assertEquals("orl", selected())
        assertNotNull(toolbar())
        compose.onNodeWithContentDescription("Copy").performClick()
        frame()
        assertEquals("orl", copied())
        assertNull(selected())
    }

    @Test
    fun aDoubleTapSelectsAWordWhoseHandlesDragItsEnds() = selecting {
        // The word "hello" sits clear of the left edge, whose hold is the drawer's.
        doubleTap(3.5f, 0.5f)
        assertEquals("hello", selected())
        // On row 0 col 0, the start handle flips below row 0, clamps inside the pane's left edge,
        // and separates cleanly from the end handle so both stay visible and grabbable.
        handles().let { (start, end) ->
            assertEquals(round(pane.top + pane.cellHeight).toInt(), start!!.top)
            assertEquals(round(pane.left).toInt(), start.left)
            assertEquals(round(pane.top + pane.cellHeight).toInt(), end!!.top)
            assertEquals(start.left + start.width, end.left)
        }
        // The end of "hello" is column 4.
        drag(false, 4f, 0f, 14f to 0f)
        assertEquals("hello world foo", selected())
        assertNotNull("back once the handle lets go", toolbar())
        drag(true, 0f, 0f, 6f to 0f)
        assertEquals("world foo", selected())
        // Dragged past the other end, the start moves on as the end; the other end stays put (its
        // word's start, in word mode).
        drag(true, 6f, 0f, 3f to 1f, 5f to 1f)
        assertEquals("foo\nsecond", selected())
    }

    @Test
    fun aHandlesDragEndsOnlyByItsOwnFingersLiftOrACancel() = selecting {
        doubleTap(3.5f, 0.5f)
        assertEquals("hello", selected())
        // A cancelled drag lets its handle go: the toolbar is back.
        handles().second!!.let { h ->
            val (x, y) = h.left + h.width / 2f to h.top + h.height / 2f
            touch(MotionEvent.ACTION_DOWN, x, y)
            touch(MotionEvent.ACTION_MOVE, x, y)
            frame()
            assertNull(toolbar())
            touch(MotionEvent.ACTION_CANCEL, x, y)
            frame()
        }
        assertNotNull(toolbar())
        assertEquals("hello", selected())
        // Another finger doesn't move it, nor end its drag by lifting; the handle's own finger
        // lifting ends it, and the other then moves nothing.
        handles().second!!.let { h ->
            val grab = Triple(0, h.left + h.width / 2f, h.top + h.height / 2f)
            val (ox, oy) = at(20.5f, 5.5f)
            touchView(view, MotionEvent.ACTION_DOWN, grab)
            touchView(view, MotionEvent.ACTION_POINTER_DOWN, grab, Triple(1, ox, oy), index = 1)
            touchView(view, MotionEvent.ACTION_POINTER_UP, grab, Triple(1, ox, oy), index = 1)
            frame()
            assertNull("still dragging", toolbar())
            touchView(view, MotionEvent.ACTION_POINTER_DOWN, grab, Triple(1, ox, oy), index = 1)
            touchView(
                view,
                MotionEvent.ACTION_MOVE,
                grab,
                Triple(1, ox + 3 * pane.cellWidth, oy),
            )
            frame()
            touchView(
                view,
                MotionEvent.ACTION_POINTER_UP,
                grab,
                Triple(1, ox + 3 * pane.cellWidth, oy),
                index = 0,
            )
            touchView(
                view,
                MotionEvent.ACTION_MOVE,
                Triple(1, ox + 6 * pane.cellWidth, oy + pane.cellHeight),
            )
            frame()
            assertNotNull("its drag ended", toolbar())
            touchView(
                view,
                MotionEvent.ACTION_UP,
                Triple(1, ox + 6 * pane.cellWidth, oy + pane.cellHeight),
            )
            frame()
        }
        assertEquals("hello", selected())
    }

    @Test
    fun aSelectionKeepsToItsTextAsOutputArrives() = selecting {
        doubleTap(3.5f, 0.5f)
        assertEquals("hello", selected())
        writeMore()
        assertEquals("hello", selected())
    }

    @Test
    fun selectAllVisibleHighlightsEachRowToItsLastContentAndShareOffersItsRows() = selecting {
        writeMore()
        doubleTap(3.5f, 0.5f)
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Select All Visible").performClick()
        frame()
        assertTrue(selected()!!.startsWith("hello world foo\nsecond line here"))
        // Each row's highlight ends at its last content: the bottom row's, blank, at its first
        // cell.
        assertEquals(
            round(pane.left).toInt() + round(pane.cellWidth).toInt(),
            fills().maxBy { it.bottom }.right,
        )
        // The mode cycles through Word to Line and keeps the menu open.
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Mode: Character").performClick()
        compose.onNodeWithText("Mode: Word").performClick()
        compose.onNodeWithText("Mode: Line").assertIsDisplayed()
        compose.onNodeWithText("Share").performClick()
        val shared = shadowOf(activity.get()).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, shared.action)
        // It offers the text of the rows that it highlights, less the blank rows at its end.
        assertEquals(
            highlighted()!!.trimEnd('\n'),
            shared
                .getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
                .getStringExtra(Intent.EXTRA_TEXT),
        )
    }

    @Test
    fun aLineSelectionsHandlesArePillsAndItsEndDraggedUpEndsItSooner() = selecting {
        writeMore()
        doubleTap(3.5f, 0.5f)
        // All the screen shows, by line.
        compose.runOnUiThread {
            view.selectionHostForTesting.selectAllVisible()
            view.selectionHostForTesting.cycleMode()
            view.selectionHostForTesting.cycleMode()
        }
        frame()
        // termlib's pills, across the middle of their rows.
        val (start, end) = handles().let { it.first!! to it.second!! }
        val middle = pane.left + pane.columns * pane.cellWidth / 2f
        assertEquals(middle, start.left + start.width / 2f, 1f)
        assertEquals(pane.top + 0.5f * pane.cellHeight, start.top + start.height / 2f, 1f)
        assertTrue(start.width > start.height)
        assertEquals(middle, end.left + end.width / 2f, 1f)
        val lines = selected()!!.lines().size
        val (x, y) = end.left + end.width / 2f to end.top + end.height / 2f
        touch(MotionEvent.ACTION_DOWN, x, y)
        touch(MotionEvent.ACTION_MOVE, x, y - 3 * pane.cellHeight)
        frame()
        touch(MotionEvent.ACTION_UP, x, y - 3 * pane.cellHeight)
        frame()
        // (Its rows below the text are blank: the end's pill moved up, from where it was
        // grabbed.)
        assertTrue(handles().second!!.top < end.top)
        assertEquals(lines, selected()!!.lines().size)
    }

    @Test
    fun selectAllSelectsEverythingAndATapClearsIt() = selecting {
        writeMore()
        doubleTap(3.5f, 0.5f)
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Select All").performClick()
        frame()
        assertTrue(selected()!!.endsWith("fourth"))
        tap(20.5f, 6.5f)
        frame()
        assertNull(selected())
        assertNull(toolbar())
    }

    @Test
    fun outputScrollingItsSelectionOffTheTopKeepsItsTextAndToolbar() = selecting {
        val history = writeHistory()
        val live = selectTop()
        val before = compose.runOnUiThread { history.maxScrollback }
        val more = clear.toInt() + 3
        write((1..more).joinToString("") { "\r\nmore $it" })
        compose.waitUntil(3_000) {
            idle(50)
            compose.runOnUiThread { history.maxScrollback } == before + more
        }
        frame()
        // It follows its text off the view's top: no handles, and its toolbar kept in view.
        assertEquals(live, selected())
        assertEquals(null to null, handles())
        assertNotNull(toolbar())
    }

    @Test
    fun backInHistoryItSelectsWhatTheViewShowsThere() = selecting {
        val history = writeHistory()
        val live = selectTop()
        // (A tap clear of its handles clears it.)
        tap(30.5f, 8.5f)
        idle(400)
        frame()
        assertNull(selected())
        // 10 lines back, the line 10 above the live view's top.
        compose.runOnUiThread { history.scrollBy(10) }
        idle(100)
        frame()
        val back = selectTop()
        assertEquals(number(live) - 10, number(back))
        // Its highlight lies on the view's row it was selected on.
        assertEquals(
            listOf(round(pane.top).toInt() + round(clear.toInt() * pane.cellHeight).toInt()),
            fills().map { it.top },
        )
        // Back at live, it keeps its text.
        compose.runOnUiThread { history.scrollToBottom() }
        frame()
        assertEquals(back, selected())
        compose.onNodeWithContentDescription("Copy").performClick()
        frame()
        assertEquals(back, copied())
    }

    @Test
    fun heldInTheTopsBandTheHistoryScrollsUnderTheSelectingFinger() = selecting {
        // termlib's auto-scroll: the selection extends up into the history, and the lift keeps
        // what it reached. A tap clears it.
        val history = writeHistory()
        hold(16.5f, 0.5f)
        idle(400)
        frame()
        assertTrue(compose.runOnUiThread { history.scrollbackPosition } > 0)
        touch(MotionEvent.ACTION_UP, at(16.5f, 0.5f).first, at(16.5f, 0.5f).second)
        frame()
        assertTrue(selected()!!.contains("\n"))
        tap(30.5f, clear)
        idle(400)
        frame()
        assertNull(selected())
    }

    @Test
    fun aStylusSelectsWithNoEdgeReachOrLiftFilter() = selecting {
        // Anything but a finger selects as upstream termlib's Terminal does. The handle follows
        // the stylus cell for cell.
        writeHistory()
        fun stylus(action: Int, x: Float, y: Float) =
            touchView(view, action, Triple(0, x, y), tool = MotionEvent.TOOL_TYPE_STYLUS)
        stylus(MotionEvent.ACTION_DOWN, at(4.5f, clear).first, at(4.5f, clear).second)
        idle(ViewConfiguration.getLongPressTimeout() + 50L)
        stylus(MotionEvent.ACTION_MOVE, at(8.5f, clear).first, at(8.5f, clear).second)
        frame()
        stylus(MotionEvent.ACTION_UP, at(8.5f, clear).first, at(8.5f, clear).second)
        frame()
        assertEquals(5, selected()!!.length)
        handles().second!!.let { h ->
            val (x, y) = h.left + h.width / 2f to h.top + h.height / 2f
            stylus(MotionEvent.ACTION_DOWN, x, y)
            stylus(MotionEvent.ACTION_MOVE, x + 2 * pane.cellWidth, y)
            frame()
            stylus(MotionEvent.ACTION_UP, x + 2 * pane.cellWidth, y)
            frame()
        }
        assertEquals(7, selected()!!.length)
    }

    @Test
    fun aSelectionGoneUnderItsFingerTakesNoMoreOfItsMoves() = selecting {
        // Here copied away: nor does it take its lift (clear of the left edge, whose drawer would
        // take the touch then).
        writeHistory()
        hold(14.5f, clear)
        assertEquals("h", selected())
        compose.runOnUiThread { view.selectionHostForTesting.copy() }
        frame()
        touch(MotionEvent.ACTION_MOVE, at(19.5f, clear).first, at(19.5f, clear).second)
        frame()
        touch(MotionEvent.ACTION_UP, at(19.5f, clear).first, at(19.5f, clear).second)
        frame()
        assertNull(selected())
        assertNull(toolbar())
    }

    @Test
    fun aBlankCellsSelectionHasNoTextSoCopyCopiesNothingAndKeepsIt() = selecting {
        writeHistory()
        compose.runOnUiThread { clipboard.setPrimaryClip(ClipData.newPlainText("test", "kept")) }
        hold(30.5f, clear)
        touch(MotionEvent.ACTION_UP, at(30.5f, clear).first, at(30.5f, clear).second)
        frame()
        assertEquals("", selected())
        compose.onNodeWithContentDescription("Copy").performClick()
        frame()
        assertEquals("kept", copied())
        assertEquals("", selected())
    }

    @Test
    fun overItsSelectionAHoldStartsNoneAndItsLiftIsATapThatClearsIt() = selecting {
        // termlib's: here over a blank cell's selection.
        writeHistory()
        hold(30.5f, clear)
        touch(MotionEvent.ACTION_UP, at(30.5f, clear).first, at(30.5f, clear).second)
        frame()
        assertEquals("", selected())
        hold(9.5f, clear)
        touch(MotionEvent.ACTION_UP, at(9.5f, clear).first, at(9.5f, clear).second)
        frame()
        assertNull(selected())
    }

    @Test
    fun pasteSendsTheClipboardsTextToTheFocusedPaneAndClearsTheSelection() = selecting {
        // (Held clear of the left edge, whose hold is the drawer's.)
        writeHistory()
        compose.runOnUiThread {
            clipboard.setPrimaryClip(ClipData.newPlainText("test", "pasted text"))
        }
        hold(9.5f, clear)
        touch(MotionEvent.ACTION_UP, at(9.5f, clear).first, at(9.5f, clear).second)
        frame()
        compose.onNodeWithContentDescription("Paste").performClick()
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread {
                connection.pastes.any { it.bytes.decodeToString() == "pasted text" }
            }
        }
        assertNull(selected())
        // The keyboard's own Paste (its menu's) pastes there too.
        compose.runOnUiThread {
            clipboard.setPrimaryClip(ClipData.newPlainText("test", "from the keyboard"))
        }
        compose.runOnUiThread {
            assertTrue(
                textEditor()!!
                    .onCreateInputConnection(EditorInfo())!!
                    .performContextMenuAction(android.R.id.paste),
            )
        }
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread {
                connection.pastes.any { it.bytes.decodeToString() == "from the keyboard" }
            }
        }
    }

    @Test
    fun twoTapsTooSlowOrTooFarApartSelectNoWord() = selecting {
        writeHistory()
        tap(12.5f, clear)
        idle(ViewConfiguration.getDoubleTapTimeout() + 50L)
        tap(12.5f, clear)
        frame()
        assertNull(selected())
        idle(500)
        tap(12.5f, clear)
        idle(100)
        tap(16.5f, clear)
        frame()
        assertNull(selected())
    }

    @Test
    fun aDoubleTapInTheLeftEdgesZoneSelectsItsWordAndHeldThereKeepsTheDrawerShut() = selecting {
        // It selects the word "row" there, and the drawer never peeks.
        writeHistory()
        assertTrue(at(0.5f, clear).first <= 32f)
        tap(0.5f, clear)
        idle(100)
        val (x, y) = at(0.5f, clear)
        touch(MotionEvent.ACTION_DOWN, x, y)
        idle(500)
        frame()
        assertEquals("row", selected())
        compose.runOnUiThread {
            assertFalse(view.popups.drawer.claimed)
            assertEquals(0f, view.popups.drawer.reveal)
        }
        touch(MotionEvent.ACTION_UP, x, y)
        frame()
        compose.runOnUiThread { assertFalse(view.popups.drawer.open) }
        assertEquals("row", selected())
    }

    @Test
    fun aSelectionGoesWhenTheDesktopHidesOrItsTileLosesTheFocus() = selecting {
        // Hidden under a route, the desktop lets it go.
        doubleTap(3.5f, 0.5f)
        assertNotNull(toolbar())
        compose.runOnUiThread { view.shown = false }
        frame()
        compose.runOnUiThread { view.shown = true }
        frame()
        assertNull(selected())
        assertNull(toolbar())
        // It goes with its tile's focus.
        hold(9.5f, 0.5f)
        touch(MotionEvent.ACTION_UP, at(9.5f, 0.5f).first, at(9.5f, 0.5f).second)
        frame()
        assertNotNull(selected())
        runBlocking { assertTrue(f.owner.focus("b").await()) }
        frame()
        assertNull(toolbar())
        assertNull(selected())
    }

    @Test
    fun aToolbarThatOutlivesItsSelectionByAFrameDoesNothing() = selecting {
        compose.runOnUiThread {
            clipboard.setPrimaryClip(ClipData.newPlainText("test", "on the clipboard"))
        }
        hold(9.5f, 0.5f)
        touch(MotionEvent.ACTION_UP, at(9.5f, 0.5f).first, at(9.5f, 0.5f).second)
        frame()
        assertNotNull(selected())
        runBlocking { assertTrue(f.owner.focus("b").await()) }
        frame()
        val host = compose.runOnUiThread { view.selectionHostForTesting }
        val pastes = compose.runOnUiThread { connection.pastes.size }
        val clip = copied()
        compose.runOnUiThread {
            host.copy()
            host.paste()
            host.selectAll()
            host.selectAllVisible()
            host.cycleMode()
            host.share()
        }
        frame()
        assertEquals(clip, copied())
        assertNull(selected())
        assertNull(shadowOf(activity.get()).nextStartedActivity)
        assertEquals(pastes, compose.runOnUiThread { connection.pastes.size })
    }

    @Test
    fun aTapOnOneTilesTerminalAndThenOneOnAnothersAreTwoTaps() = selecting {
        // At one place, and within a double tap's time: the camera moves b's terminal there, so
        // the second tap is on "seed" in b, where a double tap would select it.
        val first = SystemClock.uptimeMillis()
        tap(3.5f, 0.5f)
        val camera = f.repo.saved.viewport!!
        runBlocking {
            assertTrue(f.owner.focus("b").await())
            assertTrue(f.owner.setViewport(camera.copy(x = camera.x + 220f)).await())
        }
        compose.waitUntil(2_000) {
            frame()
            compose
                .runOnUiThread { view.terminalPanes().single() }
                .let {
                    abs(it.left - pane.left) < 1f && abs(it.top - pane.top) < 1f
                }
        }
        idle(50)
        val gap = SystemClock.uptimeMillis() - first
        assertTrue("$gap ms", gap in 60..250)
        tap(3.5f, 0.5f)
        frame()
        assertNull(selected())
    }

    @Test
    fun aTileFocusedAgainTakesItsTerminalsHistoryAfresh() = selecting {
        // Its terminal's emulator and history are taken afresh: a line ending in "end" at the
        // bottom, its word double tapped.
        writeHistory()
        runBlocking { assertTrue(f.owner.focus("b").await()) }
        frame()
        runBlocking { assertTrue(f.owner.focus("a").await()) }
        frame()
        val again = compose.runOnUiThread { view.tileHistoriesForTesting().values.single() }
        val written = compose.runOnUiThread { again.maxScrollback }
        writeEnd(again)
        assertEquals(written + 1, compose.runOnUiThread { again.maxScrollback })
        frame()
        selectEnd()
    }

    @Test
    fun threeFingersWhileAHandleDragsAreTheDesktopsAndEndTheSelection() = selecting {
        writeEnd(writeHistory())
        selectEnd()
        handles().second!!.let { h ->
            val grab = Triple(0, h.left + h.width / 2f, h.top + h.height / 2f)
            val (ox, oy) = at(20.5f, 3.5f)
            touchView(view, MotionEvent.ACTION_DOWN, grab)
            touchView(view, MotionEvent.ACTION_POINTER_DOWN, grab, Triple(1, ox, oy), index = 1)
            touchView(
                view,
                MotionEvent.ACTION_POINTER_DOWN,
                grab,
                Triple(1, ox, oy),
                Triple(2, ox, oy + 40f),
                index = 2,
            )
            frame()
            assertNull(selected())
            touchView(
                view,
                MotionEvent.ACTION_POINTER_UP,
                grab,
                Triple(1, ox, oy),
                Triple(2, ox, oy + 40f),
                index = 2,
            )
            touchView(view, MotionEvent.ACTION_POINTER_UP, grab, Triple(1, ox, oy), index = 1)
            touchView(view, MotionEvent.ACTION_UP, grab)
            frame()
        }
    }

    @Test
    fun aFingerNearAHandleButBesideItsTileIsTheDesktopsTap() = selecting {
        // In the gap beside tile a, the tap clears the focus, and the selection with it.
        writeEnd(writeHistory())
        selectEnd()
        val end = handles().second!!
        val right = compose.runOnUiThread {
            view.scene.value.layout!!
                .tiles
                .single { it.tile.id == "a" }
                .rect
                .let { it.left + it.width }
        }
        assertTrue(abs(right + 8f - (end.left + end.width / 2f)) <= 40f)
        touch(MotionEvent.ACTION_DOWN, right + 8f, end.top + end.height / 2f)
        touch(MotionEvent.ACTION_UP, right + 8f, end.top + end.height / 2f)
        compose.waitUntil(2_000) {
            frame()
            f.owner.state.value.saved!!.focusedTileId == null
        }
        assertNull(selected())
    }

    @Test
    fun overItsTilesTitleAFingerDragsTheTileAndTheSelectionStays() = selecting {
        // A first-row word's start handle flips inside the pane; touching the title bar right
        // above it still drags the tile and preserves the selection.
        doubleTap(10.5f, 0.5f)
        val word = selected()!!
        val start = handles().first!!
        assertTrue(start.top >= round(pane.top).toInt())
        val tileRect = compose.runOnUiThread {
            view.scene.value.layout!!.tiles.single { it.tile.id == "a" }.rect
        }
        val sx = pane.left + 10.5f * pane.cellWidth
        val sy = tileRect.top + (pane.top - tileRect.top) / 2f
        assertTrue(sy < pane.top)
        touch(MotionEvent.ACTION_DOWN, sx, sy)
        touch(MotionEvent.ACTION_MOVE, sx + 40f, sy)
        frame()
        touch(MotionEvent.ACTION_MOVE, sx + 60f, sy)
        frame()
        assertEquals(word, selected())
        touch(MotionEvent.ACTION_UP, sx + 60f, sy)
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread {
                view.scene.value.layout!!.tiles.single { it.tile.id == "a" }.rect.left
            } > 0
        }
        assertEquals(word, selected())
    }

    @Test
    fun whileItShowsTheKeyboardsArrowsMoveItEnterFinishesItAndEscClearsIt() = selecting {
        // termlib's keys while selecting: none reach the terminal.
        doubleTap(10.5f, 0.5f)
        val word = selected()!!
        fun key(code: Int) = compose.runOnUiThread {
            val editor = textEditor()!!
            editor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            editor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }
        val sent = compose.runOnUiThread { connection.inputs.size }
        val endBefore = handles().second!!
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        frame()
        assertTrue(selected()!!.startsWith(word.drop(1)))
        assertEquals(
            endBefore.left + pane.cellWidth,
            handles().second!!.left.toFloat(),
            1f,
        )
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        key(KeyEvent.KEYCODE_ENTER)
        frame()
        assertEquals(word, selected())
        assertNotNull(toolbar())
        key(KeyEvent.KEYCODE_ESCAPE)
        frame()
        assertNull(selected())
        assertNull(toolbar())
        // The next key, with no selection, is the first that reaches the terminal.
        key(KeyEvent.KEYCODE_ENTER)
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread { connection.inputs.size > sent }
        }
        assertEquals(
            "\r",
            compose.runOnUiThread {
                connection.inputs
                    .drop(sent)
                    .flatMap { it.second.toList() }
                    .toByteArray()
                    .decodeToString()
            },
        )
    }

    @Test
    fun aPanesPluginCopiesItsProgramsScreen() = selecting {
        // See "Where it plugs in" in docs/program-plugins.md. Share sends the same: emacs's line on
        // two rows mid-screen (clear of the edges, where a held finger scrolls the history), joined
        // without its continuation glyph. A selection that reaches into the history, which the
        // program no longer shows, is termlib's to copy.
        writeHistory()
        val columns = compose.runOnUiThread { emulator.dimensions.columns }
        val long = "x".repeat(columns - 1)
        write("\u001b[2J\u001b[11H$long\\\r\nyz")
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread { view.glView.shownTextForTesting(emulator) }.contains(long)
        }
        val paneId = compose.runOnUiThread { a.frame.value!!.panes.single().snapshot.id }
        a.programs.report(mapOf(paneId to PaneFacts("emacs", "", inMode = false)))
        compose.runOnUiThread { view.tileHistoriesForTesting().values.single().scrollToBottom() }
        // (Its tile clear of the desktop's left edge, whose hold is the drawer's.)
        runBlocking {
            assertTrue(f.owner.setViewport(DesktopViewport(-40f, 0f, 2f)).await())
        }
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread { view.terminalPanes().single() }.left > 32f
        }
        pane = compose.runOnUiThread { view.terminalPanes().single() }
        hold(0.5f, 10.5f)
        assertEquals("x", selected())
        at(0.5f, 11.5f).let { (x, y) ->
            touch(MotionEvent.ACTION_MOVE, x, y)
            frame()
            touch(MotionEvent.ACTION_UP, x, y)
        }
        frame()
        assertEquals(long + "y", selected())
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Share").performClick()
        assertEquals(
            long + "y",
            shadowOf(activity.get())
                .nextStartedActivity
                .getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
                .getStringExtra(Intent.EXTRA_TEXT),
        )
        // By line, the rows whole.
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Mode: Character").performClick()
        compose.onNodeWithText("Mode: Word").performClick()
        compose.onNodeWithText("Mode: Line").assertIsDisplayed()
        frame()
        assertEquals(long + "yz", selected())
        // All the screen shows, its blank rows trimmed; and with the history, termlib's copy.
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Select All Visible").performClick()
        frame()
        assertEquals(long + "yz", selected())
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Select All").performClick()
        frame()
        assertTrue(
            "termlib's copy, the history and all",
            selected()!!.endsWith("\n$long\\\nyz"),
        )
        compose.onNodeWithContentDescription("Copy").performClick()
        assertTrue(copied()!!.endsWith("\n$long\\\nyz"))
    }

    @Test
    fun selectionHandleOverResizeGripDragsHandleInsteadOfResizingTile() = selecting {
        // Fit tile a tightly around its 24 rows so the bottom-right word's handle overlaps GRIP.
        runBlocking {
            assertTrue(f.owner.setBounds("a", TileRect(0f, 0f, 180f, 140f), null).await())
        }
        frame()
        pane = compose.runOnUiThread { view.terminalPanes().single() }
        val rows = compose.runOnUiThread { emulator.dimensions.rows }
        val columns = compose.runOnUiThread { emulator.dimensions.columns }
        val widePrefix = " ".repeat(columns - 18)
        write("\u001b[2J\u001b[${rows};1H${widePrefix}hello       corner")
        compose.waitUntil(2_000) {
            frame()
            compose
                .runOnUiThread { view.glView.shownTextForTesting(emulator) }
                .contains("hello       corner")
        }
        val tileRectBefore = compose.runOnUiThread {
            view.scene.value.layout!!.tiles.single { it.tile.id == "a" }.rect
        }
        val density = activity.get().resources.displayMetrics.density
        val gripPx = GRIP_TOUCH_DP * density
        // Double-tap "hello" clear of the grip, then extend into "corner" so the end handle sits
        // inside the tile's bottom-right resize grip.
        doubleTap(columns - 15.5f, rows - 0.5f)
        assertEquals("hello", selected())
        drag(false, columns - 14f, rows - 1f, (columns - 1).toFloat() to (rows - 1).toFloat())
        assertEquals("hello       corner", selected())
        val end = handles().second!!
        val gx = end.left + end.width / 2f
        val gy = end.top + end.height / 2f
        assertTrue(
            "end handle center ($gx, $gy) must lie inside bottom-right GRIP of $tileRectBefore",
            gx >= tileRectBefore.left + tileRectBefore.width - gripPx &&
                gy >= tileRectBefore.top + tileRectBefore.height - gripPx,
        )
        touch(MotionEvent.ACTION_DOWN, gx, gy)
        touch(MotionEvent.ACTION_MOVE, gx - 5f * pane.cellWidth, gy)
        frame()
        assertNull("dragging handle hides toolbar", toolbar())
        touch(MotionEvent.ACTION_UP, gx - 5f * pane.cellWidth, gy)
        frame()
        val tileRectAfter = compose.runOnUiThread {
            view.scene.value.layout!!.tiles.single { it.tile.id == "a" }.rect
        }
        assertEquals(tileRectBefore, tileRectAfter)
        assertTrue(
            "selection shrank from handle drag",
            selected()!!.length < "hello       corner".length,
        )
        // Dragging the resize grip when the active selection's handles sit clear of it still
        // resizes the tile.
        tap(5f, 5f)
        frame()
        doubleTap(columns - 15.5f, rows - 0.5f)
        assertEquals("hello", selected())
        val resizeX = tileRectBefore.left + tileRectBefore.width - 10f
        val resizeY = tileRectBefore.top + tileRectBefore.height - 10f
        touch(MotionEvent.ACTION_DOWN, resizeX, resizeY)
        touch(MotionEvent.ACTION_MOVE, resizeX + 60f, resizeY + 40f)
        frame()
        touch(MotionEvent.ACTION_UP, resizeX + 60f, resizeY + 40f)
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread {
                view.scene.value.layout!!.tiles.single { it.tile.id == "a" }.rect.width
            } > tileRectBefore.width
        }
    }

    @Test
    fun activeSelectionSuppressesLeftEdgeDrawerAndUpdatesGestureExclusionRects() = selecting {
        doubleTap(3.5f, 0.5f)
        assertEquals("hello", selected())
        val exclusionActive = compose.runOnUiThread {
            ViewCompat.getSystemGestureExclusionRects(view).toList()
        }
        assertTrue("edge handle registers system gesture exclusion", exclusionActive.isNotEmpty())
        assertTrue(exclusionActive.any { it.left == 0 && it.height() > 0 })

        // Holding and swiping from the left edge while selection is active does not peek or open
        // the drawer.
        val edgeY = pane.top + 10f * pane.cellHeight
        touch(MotionEvent.ACTION_DOWN, 5f, edgeY)
        idle(DRAWER_PEEK_MILLIS + 60L)
        frame()
        touch(MotionEvent.ACTION_MOVE, 220f, edgeY)
        frame()
        compose.runOnUiThread {
            assertFalse(view.popups.drawer.claimed)
            assertFalse(view.popups.drawer.open)
        }
        touch(MotionEvent.ACTION_UP, 220f, edgeY)
        frame()

        // Clearing selection clears system gesture exclusion rects.
        compose.runOnUiThread { view.selectionHostForTesting.copy() }
        frame()
        assertEquals(
            emptyList<android.graphics.Rect>(),
            compose.runOnUiThread { ViewCompat.getSystemGestureExclusionRects(view).toList() },
        )

        // Hiding the desktop also clears active exclusion rects.
        doubleTap(3.5f, 0.5f)
        assertTrue(
            compose.runOnUiThread { ViewCompat.getSystemGestureExclusionRects(view).isNotEmpty() },
        )
        compose.runOnUiThread { view.shown = false }
        frame()
        assertEquals(
            emptyList<android.graphics.Rect>(),
            compose.runOnUiThread { ViewCompat.getSystemGestureExclusionRects(view).toList() },
        )
    }

    @Test
    fun mouseHoldDragReachesEdgeAndSelectTextMenuAllowsOneShotNativeSelection() = selecting {
        // Before mouse tracking turns on, Select text is NOT shown in the tile menu (nor when
        // offline/missing frame or pane).
        assertFalse(isPaneMouseTracking(null, 7uL))
        assertFalse(isPaneMouseTracking(a.frame.value, null))
        assertFalse(isPaneMouseTracking(a.frame.value, 999uL))
        assertFalse(isPaneMouseTracking(a.frame.value, a.frame.value!!.panes.single().snapshot.id))
        compose.runOnUiThread {
            view.popups.menu = TileMenuAt("a", "a", PixelRect(0, 0, 40, 20), "host")
        }
        frame()
        compose.onNode(androidx.compose.ui.test.hasTestTag("Commands a")).assertExists()
        compose.onNode(androidx.compose.ui.test.hasTestTag("Select text a")).assertDoesNotExist()
        compose.runOnUiThread { view.popups.menu = null }
        frame()

        // Enable SGR button-event mouse tracking (as Codex and Claude Code do).
        runBlocking {
            a.frame.value!!
                .panes
                .single()
                .engine
                .writeOutput("\u001b[?1002h\u001b[?1006h".toByteArray())
        }
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread {
                a.frame.value!!.panes.single().engine.mouseScrollState.mode.tracking !=
                    com.tntmux.core.input.TerminalMouseTracking.OFF
            }
        }
        frame()

        // Vertical drag still sends wheel events cleanly.
        val beforeWheel = compose.runOnUiThread { connection.inputs.size }
        val (wx, wy) = at(20.5f, 5.5f)
        touch(MotionEvent.ACTION_DOWN, wx, wy)
        idle(TileTerminalTouch.SECOND_TOUCH_MILLIS + 10L)
        touch(MotionEvent.ACTION_MOVE, wx, wy + 50f)
        frame()
        touch(MotionEvent.ACTION_UP, wx, wy + 50f)
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread { connection.inputs.size > beforeWheel }
        }

        // Long-press and drag left into the edge band sends SGR press/drag reaching column 1
        // (0-based column 0) and releases cleanly on lift.
        val beforeMouse = compose.runOnUiThread { connection.inputs.size }
        hold(25.5f, 0.5f)
        val (leftX, leftY) = at(2.5f, 0.5f)
        touch(MotionEvent.ACTION_MOVE, leftX, leftY)
        frame()
        touch(MotionEvent.ACTION_UP, leftX, leftY)
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread { connection.inputs.size > beforeMouse }
        }
        val mouseBytes =
            compose
                .runOnUiThread { connection.inputs.drop(beforeMouse) }
                .joinToString("") { it.second.decodeToString() }
        assertTrue(
            "expected SGR drag reaching column 1 in $mouseBytes",
            mouseBytes.contains(";1;1M"),
        )
        assertTrue("expected SGR release in $mouseBytes", mouseBytes.contains("m"))
        assertNull("mouse tracking consumed the hold instead of native selection", selected())

        // If mouse tracking turns OFF mid-hold, dragging drains cleanly without error.
        hold(20.5f, 0.5f)
        runBlocking {
            a.frame.value!!
                .panes
                .single()
                .engine
                .writeOutput("\u001b[?1002l\u001b[?1006l".toByteArray())
        }
        frame()
        touch(MotionEvent.ACTION_MOVE, leftX, leftY)
        frame()
        touch(MotionEvent.ACTION_UP, leftX, leftY)
        frame()
        runBlocking {
            a.frame.value!!
                .panes
                .single()
                .engine
                .writeOutput("\u001b[?1002h\u001b[?1006h".toByteArray())
        }
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread {
                a.frame.value!!.panes.single().engine.mouseScrollState.mode.tracking !=
                    com.tntmux.core.input.TerminalMouseTracking.OFF
            }
        }
        frame()

        // Opening the tile menu on a mouse-tracking tile offers "Select text" for one-shot native
        // handle selection, then restores mouse tracking once selection clears.
        compose.runOnUiThread {
            view.popups.menu = TileMenuAt("a", "a", PixelRect(0, 0, 40, 20), "host")
        }
        frame()
        compose
            .onNode(
                androidx.compose.ui.test.hasTestTag("Select text a"),
            )
            .performClick()
        frame()
        doubleTap(3.5f, 0.5f)
        assertEquals("hello", selected())
        compose.onNodeWithContentDescription("Copy").performClick()
        frame()
        assertEquals("hello", copied())
        assertNull(selected())

        // Mouse tracking is restored automatically after copying/clearing selection.
        doubleTap(3.5f, 0.5f)
        assertNull("mouse tracking restored after one-shot selection", selected())

        // Focus leaving the tile without selecting also clears the one-shot bypass.
        compose.runOnUiThread {
            view.popups.menu = TileMenuAt("a", "a", PixelRect(0, 0, 40, 20), "host")
        }
        frame()
        compose.onNode(androidx.compose.ui.test.hasTestTag("Select text a")).performClick()
        frame()
        runBlocking { assertTrue(f.owner.focus("b").await()) }
        frame()
        runBlocking { assertTrue(f.owner.focus("a").await()) }
        frame()
        doubleTap(3.5f, 0.5f)
        assertNull("focus switch cleared unused one-shot bypass", selected())
    }

    @Test
    fun interruptedHandleDragAndRapidLongPressLifecycleDoNotCrash() = selecting {
        // An interrupted handle drag (pointer lost after exiting/hide or new pointer ID) ends
        // cleanly without throwing on findPointerIndex == -1.
        doubleTap(3.5f, 0.5f)
        assertEquals("hello", selected())
        val endHandle = handles().second!!
        val hx = endHandle.left + endHandle.width / 2f
        val hy = endHandle.top + endHandle.height / 2f
        touchView(view, MotionEvent.ACTION_DOWN, Triple(0, hx, hy))
        touchView(view, MotionEvent.ACTION_MOVE, Triple(0, hx + pane.cellWidth, hy))
        frame()
        // Send a move event missing pointer 0 (only pointer 2 present): handleDrag clears safely.
        touchView(view, MotionEvent.ACTION_MOVE, Triple(2, hx + 2 * pane.cellWidth, hy))
        frame()
        assertNotNull("selection stays intact after handle drag recovery", selected())
        assertNotNull("toolbar returns after interrupted handle drag ends", toolbar())

        // Hiding the desktop while a long-press timer is pending cancels the hold cleanly.
        val (x, y) = at(7.5f, 0.5f)
        touch(MotionEvent.ACTION_DOWN, x, y)
        compose.runOnUiThread { view.shown = false }
        frame()
        idle(ViewConfiguration.getLongPressTimeout() + 100L)
        compose.runOnUiThread { view.shown = true }
        frame()
        assertNull("cancelled hold did not start a selection while hidden", selected())

        // Back-to-back ACTION_DOWN events without an intervening ACTION_UP cancel the first hold.
        val holdTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        touch(MotionEvent.ACTION_DOWN, x, y)
        idle(50)
        touch(MotionEvent.ACTION_DOWN, x, y)
        idle(holdTimeout - 25L)
        assertNull("first hold was cancelled by the second ACTION_DOWN", selected())
        idle(75L)
        touch(MotionEvent.ACTION_UP, x, y)
        frame()
        assertNotNull(toolbar())

        // Magnifier calls with non-finite coordinates or after release are safe no-ops, and
        // touches dispatched after detach return false cleanly.
        compose.runOnUiThread {
            view.glView.magnify(Float.NaN, 10f, 10f, 10f)
            view.glView.magnify(10f, Float.POSITIVE_INFINITY, 10f, 10f)
            view.glView.endMagnify()
            (view.parent as? FrameLayout)?.removeView(view)
            val detached = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, x, y, 0)
            try {
                assertFalse(view.onTouchEvent(detached))
            } finally {
                detached.recycle()
            }
            view.release()
            view.glView.magnify(10f, 10f, 10f, 10f)
            view.glView.endMagnify()
        }
    }

    /** Runs [block] on a fresh [Selecting] desktop, and releases it after. */
    private fun selecting(block: Selecting.() -> Unit) {
        val desktop = Selecting()
        try {
            desktop.start()
            desktop.block()
        } finally {
            desktop.close()
        }
    }

    /**
     * Tile a focused at zoom 2 on an 800 by 600 desktop, live with tile b, its terminal showing
     * "hello world foo" above "second line here" as the GL thread drew it; and what a case does
     * with its selection. Positions are in cells of a's one pane ([at]).
     */
    private inner class Selecting {
        val f =
            SavedWorkspaceFixture(
                desktopCollection().copy(viewport = DesktopViewport(0f, 0f, 2f)),
                native = true,
            )
        lateinit var view: DesktopView
        lateinit var a: TerminalController
        lateinit var emulator: TerminalEmulator
        lateinit var pane: TerminalPaneAt
        val clipboard: ClipboardManager =
            activity.get().getSystemService(ClipboardManager::class.java)

        /** Session 42's connection, tile a's. */
        val connection
            get() = f.raw.connections.first { it.snapshots.first().sessionId == 42uL }

        /** The first row clear of the top's band, where a held finger scrolls the history. */
        val clear: Float
            get() =
                ceil(
                    TerminalGlSelectionTouch.AUTO_SCROLL_EDGE_DP *
                        activity.get().resources.displayMetrics.density / pane.cellHeight,
                ) + 0.5f

        fun start() {
            compose.runOnUiThread {
                view =
                    testDesktopView(activity.get(), f.owner).apply {
                        routes = noopDesktopRoutes
                    }
                activity
                    .get()
                    .setContentView(
                        FrameLayout(activity.get()).apply {
                            addView(view, FrameLayout.LayoutParams(800, 600))
                        },
                    )
                view.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            a = f.owner.controller("a")!!
            emulator = compose.runOnUiThread {
                a.frame.value!!.panes.single().engine.emulator.value!!
            }
            write("\u001b[2J\u001b[Hhello world foo\r\nsecond line here")
            // Wait for the GL thread, which takes termlib's snapshots in real time, to take the
            // screen a finger selects from.
            compose.waitUntil(2_000) {
                frame()
                compose
                    .runOnUiThread { view.glView.shownTextForTesting(emulator) }
                    .startsWith("hello world foo\nsecond line here")
            }
            pane = compose.runOnUiThread { view.terminalPanes().single() }
        }

        fun close() = compose.runOnIdle {
            if (::view.isInitialized) view.release()
            activity.get().setContent {}
            f.close()
        }

        fun frame() = idle(16)

        fun touch(action: Int, x: Float, y: Float) = touchView(view, action, Triple(0, x, y))

        fun write(text: String) = compose.runOnUiThread {
            emulator.writeInput(text.encodeToByteArray())
        }

        fun toolbar() = compose.runOnUiThread { view.popups.selection }

        fun handles() = compose.runOnUiThread { view.shownHandles() }

        fun copied() = clipboard.primaryClip?.getItemAt(0)?.text?.toString()

        fun fills() =
            compose
                .runOnUiThread { view.glView.chromeForTesting().layers.flatMap { it.over } }
                .filterIsInstance<TerminalGlFill>()
                .filter { it.color == DesktopPalette.LIGHT.selection }

        /**
         * The text of the cells that the selection highlights, on the screen that the view shows.
         * It's the selection's text where that shows unwrapped, a character a cell.
         */
        fun highlighted(): String? = compose.runOnUiThread {
            val shown = view.selectionShown() ?: return@runOnUiThread null
            val lines = view.glView.shownTextForTesting(emulator).lines()
            val cells = shown.pane
            shown.highlights.joinToString("\n") { r ->
                val row = Math.round((r.top - cells.top) / cells.cellHeight)
                val from = Math.round((r.left - cells.left) / cells.cellWidth)
                val to = Math.round((r.left + r.width - cells.left) / cells.cellWidth)
                lines.getOrElse(row) { "" }.padEnd(to).substring(from, to).trimEnd()
            }
        }

        /**
         * What the selection holds. While its toolbar shows, that's the text that its Share offers,
         * which keeps it. While a finger extends it, that's the text it highlights.
         */
        fun selected(): String? {
            if (toolbar() == null) return highlighted()
            compose.onNodeWithContentDescription("More options").performClick()
            compose.onNodeWithText("Share").performClick()
            return shadowOf(activity.get())
                .nextStartedActivity
                ?.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                ?.getStringExtra(Intent.EXTRA_TEXT)
        }

        fun at(column: Float, row: Float) =
            pane.left + column * pane.cellWidth to pane.top + row * pane.cellHeight

        /** A finger held at a cell past the long-press timeout, and not lifted. */
        fun hold(column: Float, row: Float) {
            val (x, y) = at(column, row)
            touch(MotionEvent.ACTION_DOWN, x, y)
            idle(ViewConfiguration.getLongPressTimeout() + 50L)
        }

        fun tap(column: Float, row: Float) {
            val (x, y) = at(column, row)
            tap(view, x, y)
        }

        fun doubleTap(column: Float, row: Float) {
            tap(column, row)
            idle(100)
            tap(column, row)
            frame()
        }

        /**
         * Drags a handle, the [start]'s or the end's, from the cell it grabbed (the end of "hello"
         * is column 4) through the cells [to], by the finger's move from the handle's center.
         */
        fun drag(start: Boolean, fromColumn: Float, fromRow: Float, vararg to: Pair<Float, Float>) {
            val handle = handles().let { if (start) it.first else it.second }!!
            val (x, y) = handle.left + handle.width / 2f to handle.top + handle.height / 2f
            touch(MotionEvent.ACTION_DOWN, x, y)
            for ((column, row) in to) {
                touch(
                    MotionEvent.ACTION_MOVE,
                    x + (column - fromColumn) * pane.cellWidth,
                    y + (row - fromRow) * pane.cellHeight,
                )
                frame()
                assertNull("no toolbar while a handle drags", toolbar())
            }
            val (column, row) = to.last()
            touch(
                MotionEvent.ACTION_UP,
                x + (column - fromColumn) * pane.cellWidth,
                y + (row - fromRow) * pane.cellHeight,
            )
            frame()
        }

        /**
         * Writes "third" and "fourth" below the two lines, and waits for the GL thread to show
         * them.
         */
        fun writeMore() {
            write("\r\nthird\r\nfourth")
            idle(200)
            compose.waitUntil(2_000) {
                frame()
                compose
                    .runOnUiThread { view.glView.shownTextForTesting(emulator) }
                    .contains("fourth")
            }
            frame()
        }

        /**
         * Writes "third" and "fourth" and then 40 rows of history from "row 1 of the history" on,
         * and returns tile a's history once the view has taken them.
         */
        fun writeHistory(): ScrollController {
            val history = compose.runOnUiThread { view.tileHistoriesForTesting().values.single() }
            val before = compose.runOnUiThread { history.maxScrollback }
            write(
                "\r\nthird\r\nfourth" + (1..40).joinToString("") { "\r\nrow $it of the history" },
            )
            // (The GL thread gives the view each snapshot: wait for the last, its cursor 40 lines
            // below "fourth"'s row 3.)
            val scrolled = 43 - (emulator.dimensions.rows - 1)
            compose.waitUntil(3_000) {
                idle(50)
                compose.runOnUiThread { history.maxScrollback } == before + scrolled
            }
            frame()
            return history
        }

        /** Selects the top clear row from column 16 back to its start, and returns its text. */
        fun selectTop(): String {
            hold(16.5f, clear)
            val (x, y) = at(0.5f, clear)
            touch(MotionEvent.ACTION_MOVE, x, y)
            touch(MotionEvent.ACTION_UP, x, y)
            frame()
            return selected()!!
        }

        /** The number of a "row N of the history" line. */
        fun number(text: String) =
            Regex("row (\\d+) of the hi.*").matchEntire(text)?.groupValues?.get(1)?.toInt()
                ?: throw AssertionError(text)

        /** Writes a bottom row of x's that ends in "end" once [history] has the row it scrolls. */
        fun writeEnd(history: ScrollController) {
            val written = compose.runOnUiThread { history.maxScrollback }
            write("\r\n" + "x".repeat(pane.columns - 4) + " end")
            compose.waitUntil(3_000) {
                idle(50)
                compose.runOnUiThread { history.maxScrollback } != written
            }
            frame()
        }

        /** Double taps the word "end" that ends the bottom row. */
        fun selectEnd() {
            idle(500)
            doubleTap(pane.columns - 2.5f, pane.rows - 0.5f)
            assertEquals("end", selected())
        }
    }
}

/** Where this desktop's scene shows its selection's handles: none without a selection. */
private fun DesktopView.shownHandles(): Pair<PixelRect?, PixelRect?> =
    scene.value.tiles.values.firstNotNullOfOrNull { it.selection }?.handles ?: (null to null)
