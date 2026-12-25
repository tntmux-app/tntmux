package com.tntmux.feature.desktop

import android.os.IBinder
import android.os.Looper
import android.os.ResultReceiver
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.view.ViewCompat
import com.tntmux.core.input.KEY_HOLD_MILLIS
import com.tntmux.core.input.KEY_REPEAT_MILLIS
import com.tntmux.core.input.LatchState
import com.tntmux.core.input.ModifierLatch
import com.tntmux.core.input.SavedMacro
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.TileRect
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.testing.install
import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalEngine
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.terminal.gl.TerminalGlPreview
import com.tntmux.terminal.termlib.keyHandlersForTesting
import com.tntmux.terminal.termlib.previewForTesting
import com.tntmux.terminal.termlib.softKeyboardShowsForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowInputMethodManager

/**
 * The desktop's extra-keys row follows the soft keyboard and the focused pane, and TalkBack can use
 * it. Each case starts with tile a focused, split into panes 7 and 8, on a 400 by 302 desktop,
 * under a soft keyboard 120 high while it shows ([KeysRow]).
 *
 * [ExtraKeysRowViewTest] presses the row's keys on their own, `:core:input`'s `ExtraKeyCatalogTest`
 * latches their modifiers and fits their rows, and [DesktopStateHolderTest] decides when the
 * desktop hides a keyboard that nobody asked for.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [37],
    qualifiers = "w411dp-h891dp",
    shadows = [DesktopExtraKeysRowTest.HideCountingInputMethodManager::class],
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class DesktopExtraKeysRowTest : DesktopComposeHostTest() {
    @Test
    fun beforeItsWorkspaceLoadsTheRowTakesNoRoom() = keysRow {
        // The alerts strip, which sits on the row, sits on the keyboard.
        start()
        fun strip() = (view.alertsStrip.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        compose.runOnUiThread {
            assertNull(f.owner.state.value.saved)
            activity.get().window.decorView.dispatchApplyWindowInsets(imeInsets(false, 0))
            assertEquals(0, strip())
            activity.get().window.decorView.dispatchApplyWindowInsets(imeInsets(true, 120))
            assertEquals(120, strip())
        }
    }

    @Test
    fun aFocusedTileWithNoTerminalYetShowsTheRowInert() = keysRow {
        // Loaded and not yet connected, with Keys while the keyboard is hidden on: the row shows
        // inert rather than leaving its room blank, and so it does with the keyboard up.
        start()
        load()
        settings { it.copy(keysWithoutKeyboard = true) }
        frame()
        compose.runOnUiThread {
            assertNull(f.owner.controller("a"))
            assertEquals(View.VISIBLE, row().visibility)
            assertFalse(find(row(), "Terminal key Esc")!!.isEnabled)
            assertFalse(find(row(), "Show keyboard")!!.isEnabled)
            assertEquals(View.VISIBLE, find(row(), "Edit extra keys")!!.visibility)
        }
        settings { it.copy(keysWithoutKeyboard = true, showExtraKeysEditButton = false) }
        frame()
        compose.runOnUiThread {
            assertEquals(View.GONE, find(row(), "Edit extra keys")!!.visibility)
            assertEquals(View.VISIBLE, find(row(), "Show keyboard")!!.visibility)
        }
        ime(true)
        assertEquals(View.VISIBLE, row().visibility)
    }

    @Test
    fun whileTheKeyboardShowsTwoRowsOfKeysSitAboveItAndTheDesktopAboveThem() = keysRow {
        // Seven equal keys a row, and the desktop laid out once. The row and keyboard exclude
        // usable space without resizing the surface: neither transition does (a resized surface
        // showed a black strip until it drew again).
        live()
        assertEquals(View.GONE, row().visibility)
        watchLayouts()
        ime(true)
        assertEquals(listOf(302 - 120 - px(80)), heights)
        ime(true) // Repeated delivery must be idempotent.
        assertEquals(listOf(302 - 120 - px(80)), heights)
        ime(true, 150) // Suggestion rows/keyboard mode can change height while visible.
        assertEquals(302 - 150 - px(80), view.scene.value.desktop.height)
        assertEquals(302 - 150 - px(80), row().top)
        ime(true, 120)
        assertEquals(302 - 120 - px(80), view.scene.value.desktop.height)
        assertEquals(emptyList<Int>(), surfaces)
        compose.runOnUiThread {
            assertEquals(View.VISIBLE, row().visibility)
            assertEquals(302, view.glView.height)
            assertEquals(302 - 120 - px(80), row().top)
            assertEquals(px(80), row().height)
            // The editor's "…" key takes 40 dp beside the rows.
            assertEquals((400 - px(40)) / 7, key("Terminal key Esc").width)
            assertEquals(
                400 - px(40),
                key("Terminal key Page down").right - key("Terminal key Tab").left,
            )
            assertEquals(px(40), key("Edit extra keys").width)
        }
    }

    @Test
    fun hidingTheEditButtonReclaimsItsWidthAndHidesAnOtherwiseEmptyRow() = keysRow {
        live()
        ime(true)
        settings { it.copy(showExtraKeysEditButton = false) }
        frame()
        compose.runOnUiThread {
            assertEquals(View.VISIBLE, row().visibility)
            assertEquals(View.GONE, key("Edit extra keys").visibility)
            assertEquals(400 / 7, key("Terminal key Esc").width)
        }
        // With no configured keys and neither side button visible, the empty row hides cleanly.
        settings { it.copy(extraKeys = emptyList(), showExtraKeysEditButton = false) }
        frame()
        assertEquals(View.GONE, row().visibility)
        // With the keyboard hidden and keysWithoutKeyboard enabled, the keyboard button stays.
        ime(false)
        settings {
            it.copy(
                extraKeys = emptyList(),
                keysWithoutKeyboard = true,
                showExtraKeysEditButton = false,
            )
        }
        frame()
        compose.runOnUiThread {
            assertEquals(View.VISIBLE, row().visibility)
            assertEquals(View.GONE, key("Edit extra keys").visibility)
            assertEquals(View.VISIBLE, key("Show keyboard").visibility)
        }
    }

    @Test
    fun aStickyCtrlMakesTheSuggestingEditorPlainUntilItsKey() = keysRow {
        // With Keyboard suggestions the editor is a text field's, but a sticky Ctrl makes it a
        // plain one until its key, so the IME sends Ctrl+C rather than composing "c" (termlib's
        // shortcut input).
        live()
        ime(true)
        fun inputType() = compose.runOnUiThread {
            EditorInfo().also { textEditor()!!.onCreateInputConnection(it) }.inputType
        }
        settings { it.copy(keyboardSuggestions = true) }
        frame()
        assertEquals(EditorInfo.TYPE_CLASS_TEXT, inputType())
        compose.runOnUiThread { key("Control modifier").performClick() }
        frame()
        assertNotEquals(0, inputType() and EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        compose.runOnUiThread {
            textEditor()!!.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C))
            textEditor()!!.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_C))
        }
        settle(1)
        assertEquals(7uL to listOf<Byte>(3), sent().single())
        frame()
        assertEquals(EditorInfo.TYPE_CLASS_TEXT, inputType())
    }

    @Test
    fun aKeyFromTheRowEndsAComposition() = keysRow {
        // What was composed stays as typed, and the IME starts afresh, so it can't correct text
        // the key may have changed (a recalled command line, say).
        live()
        ime(true)
        settings { it.copy(keyboardSuggestions = true) }
        frame()
        compose.runOnUiThread { connection.inputs.clear() }
        // (Once the desktop's check of the screen, 300 ms after it changed, is over: the editor
        // then holds the line before the cursor until output changes it.)
        idle(350)
        val ime = compose.runOnUiThread { textEditor()!!.onCreateInputConnection(EditorInfo())!! }
        compose.runOnUiThread { assertTrue(ime.setComposingText("gti", 1)) }
        settle(1)
        compose.runOnUiThread { key("Terminal key Esc").performClick() }
        settle(2)
        assertEquals("", compose.runOnUiThread { ime.getTextBeforeCursor(10, 0).toString() })
        compose.runOnUiThread { assertTrue(ime.setComposingText("x", 1)) }
        settle(3)
        assertEquals(
            listOf("gti", "\u001b", "x"),
            sent().map { (_, bytes) -> bytes.toByteArray().decodeToString() },
        )
    }

    @Test
    fun aPaneFocusChangeRetargetsTheRowAndClearsTheOldPanesLatch() = keysRow {
        live()
        ime(true)
        compose.runOnUiThread { key("Control modifier").performClick() }
        frame()
        assertEquals(LatchState.NEXT_KEY, latch(7uL).state(TerminalModifier.CTRL))
        node("Control modifier").let {
            assertEquals("Next key", it.stateDescription)
            assertTrue(it.isSelected)
        }
        // Set as it changes, so TalkBack hears it.
        assertEquals(
            "Next key",
            compose.runOnUiThread { ViewCompat.getStateDescription(key("Control modifier")) },
        )
        focusPane(8u)
        assertEquals(ModifierLatch(), latch(7uL))
        node("Control modifier").let {
            assertEquals("Off", it.stateDescription)
            assertFalse(it.isSelected)
        }
    }

    @Test
    fun paneEditingTurnsTheRowInertWhileTheKeyboardHidesAndShows() = keysRow {
        // Pane editing takes the terminal's input. Nor does a drag on the inert row move the
        // desktop.
        live()
        ime(true)
        focusPane(8u)
        compose.runOnUiThread { connection.inputs.clear() }
        compose.runOnUiThread { owner.setPaneEditMode(PaneEditMode.REARRANGE) }
        frame()
        compose.runOnUiThread {
            assertFalse(key("Terminal key Esc").isEnabled)
            key("Terminal key Esc").performClick()
            key("Alt modifier")
                .performAccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, null)
        }
        assertTrue(
            "a disabled key offers no lock",
            node("Alt modifier").actionList.none {
                it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK
            },
        )
        touchKey("Terminal key Esc", MotionEvent.ACTION_DOWN)
        touchKey("Terminal key Esc", MotionEvent.ACTION_UP)
        val rowTop = compose.runOnUiThread { row().top + 10f }
        val camera = f.repo.saved.viewport
        touchView(view, MotionEvent.ACTION_DOWN, Triple(0, 30f, rowTop))
        touchView(view, MotionEvent.ACTION_MOVE, Triple(0, 130f, rowTop))
        touchView(view, MotionEvent.ACTION_MOVE, Triple(0, 230f, rowTop - 40f))
        touchView(view, MotionEvent.ACTION_UP, Triple(0, 230f, rowTop - 40f))
        frame()
        assertEquals(
            TerminalGlPreview.NONE,
            compose.runOnUiThread { view.glView.previewForTesting() },
        )
        assertEquals(camera, f.repo.saved.viewport)
        ime(false)
        assertEquals(View.GONE, row().visibility)
        ime(true)
        compose.runOnUiThread { assertFalse(key("Terminal key Esc").isEnabled) }
        assertEquals(PaneEditMode.REARRANGE, owner.paneEditMode.value)
        compose.runOnUiThread { owner.setPaneEditMode(PaneEditMode.NONE) }
        frame()
        compose.runOnUiThread { assertTrue(key("Terminal key Esc").isEnabled) }
        assertEquals(ModifierLatch(), latch(8uL))
        assertEquals(emptyList<Pair<ULong, List<Byte>>>(), sent())
    }

    @Test
    fun talkBackActivatesKeysAndItsLongClickLocksAModifierThenUnlocksIt() = keysRow {
        live()
        ime(true)
        focusPane(8u)
        compose.runOnUiThread { connection.inputs.clear() }
        compose.runOnUiThread {
            assertTrue(
                key("Alt modifier")
                    .performAccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, null),
            )
            assertTrue(
                key("Terminal key Esc")
                    .performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null),
            )
        }
        settle(1)
        assertEquals(8uL to listOf<Byte>(27, 27), sent().single())
        assertEquals(LatchState.LOCKED, latch(8uL).state(TerminalModifier.ALT))
        node("Alt modifier").let { info ->
            assertEquals(Button::class.java.name, info.className)
            assertEquals("Locked", info.stateDescription)
            assertTrue(info.isSelected)
            assertEquals(
                "Unlock",
                info.actionList.single { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }.label,
            )
        }
        node("Terminal key Esc").let { info ->
            assertEquals(Button::class.java.name, info.className)
            assertNull(info.stateDescription)
        }
        compose.runOnUiThread {
            key("Alt modifier").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)
        }
        frame()
        assertEquals(ModifierLatch(), latch(8uL))
        assertEquals(
            "Lock",
            node("Alt modifier")
                .actionList
                .single { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }
                .label,
        )
    }

    @Test
    fun aKeysTapFiresOnReleaseAndNeverTakesTheTerminalsFocus() = keysRow {
        // A second finger changes nothing.
        live()
        ime(true)
        focusPane(8u)
        compose.runOnUiThread { connection.inputs.clear() }
        val tab = compose.runOnUiThread { row().top + px(40) + 10f }
        touchView(view, MotionEvent.ACTION_DOWN, Triple(0, 10f, tab))
        idle(100)
        touchView(
            view,
            MotionEvent.ACTION_POINTER_DOWN,
            Triple(0, 10f, tab),
            Triple(1, 20f, tab),
            index = 1,
        )
        assertEquals(0, sent().size)
        touchView(
            view,
            MotionEvent.ACTION_POINTER_UP,
            Triple(0, 10f, tab),
            Triple(1, 20f, tab),
            index = 1,
        )
        touchView(view, MotionEvent.ACTION_UP, Triple(0, 10f, tab))
        settle(1)
        assertEquals(listOf<Byte>(9), sent().last().second)
        compose.runOnUiThread { assertTrue("keys never take focus", textEditor()!!.isFocused) }
    }

    @Test
    fun aHeldUpRepeatsIntoTheFocusedPaneUntilItsRelease() = keysRow {
        // Each press lays the desktop out, which shows the row again: the key's touch outlasts it.
        live()
        ime(true)
        focusPane(8u)
        touchKey("Terminal key Up", MotionEvent.ACTION_DOWN)
        idle(KEY_HOLD_MILLIS + 3 * KEY_REPEAT_MILLIS + 10)
        touchKey("Terminal key Up", MotionEvent.ACTION_UP)
        idle(KEY_HOLD_MILLIS)
        compose.waitUntil(2_000) {
            frame()
            ups() >= 4
        }
        frame()
        assertEquals(4, ups())
    }

    @Test
    fun aNewPaneEndsAHeldKeysTouchSoItNeverRepeatsIntoIt() = keysRow {
        live()
        ime(true)
        focusPane(8u)
        touchKey("Terminal key Up", MotionEvent.ACTION_DOWN)
        idle(KEY_HOLD_MILLIS + 10)
        // It fires before the pane changes.
        compose.waitUntil(2_000) {
            frame()
            ups() > 0
        }
        compose.runOnUiThread { owner.focusPane(7u) }
        compose.waitUntil(2_000) {
            frame()
            owner.engine === engines.getValue(7u)
        }
        idle(200)
        val repeated = ups()
        idle(5 * KEY_REPEAT_MILLIS)
        touchKey("Terminal key Up", MotionEvent.ACTION_UP)
        idle(200)
        assertEquals(repeated, ups())
    }

    @Test
    fun aHiddenRowLeavesNoModifierArmedAndTheDesktopTakesItsRoomBack() = keysRow {
        live()
        ime(true)
        focusPane(8u)
        watchLayouts()
        compose.runOnUiThread { key("Control modifier").performClick() }
        frame()
        assertEquals(LatchState.NEXT_KEY, latch(8uL).state(TerminalModifier.CTRL))
        heights.clear()
        ime(false)
        assertEquals(ModifierLatch(), latch(8uL))
        assertEquals(View.GONE, row().visibility)
        assertEquals(listOf(302), heights)
    }

    @Test
    fun aRequestedEditorSurvivesTheKeyboardCoveringTheWholeDesktop() = keysRow {
        // Past dismissal and output-pause deadlines.
        live()
        compose.runOnUiThread { view.softKeyboardRequested = true }
        ime(true)
        val retainedEditor = textEditor()!!
        val retainedHandlers = compose.runOnUiThread { view.glView.keyHandlersForTesting() }
        val retainedShows = compose.runOnUiThread { view.glView.softKeyboardShowsForTesting() }
        ime(true, height = 302)
        idle(6_000)
        frame()
        compose.runOnUiThread {
            assertEquals(0, view.scene.value.desktop.height)
            assertSame(retainedEditor, textEditor())
            assertTrue(retainedEditor.isFocused)
            assertFalse(owner.outputSuspended.value)
            assertEquals(retainedHandlers, view.glView.keyHandlersForTesting())
            assertEquals(retainedShows, view.glView.softKeyboardShowsForTesting())
        }
    }

    @Test
    fun theWindowTakingTheFocusBackLeavesAnAskedForKeyboardAndItsInputAlone() = keysRow {
        // As a dialog closing gives it back. Typing still reaches the terminal under a keyboard
        // that covers the whole desktop.
        live()
        compose.runOnUiThread { view.softKeyboardRequested = true }
        ime(true)
        val retainedEditor = textEditor()!!
        ime(true, height = 302)
        idle(6_000)
        frame()
        val beforeRefocus = hides()
        windowFocus(false)
        windowFocus(true)
        frame()
        assertEquals(beforeRefocus, hides())
        val beforeOccludedInput = sent().size
        compose.runOnUiThread {
            assertTrue(retainedEditor.onCreateInputConnection(EditorInfo())!!.commitText("q", 1))
        }
        settle(beforeOccludedInput + 1)
        assertEquals(listOf('q'.code.toByte()), sent().last().second)
    }

    @Test
    fun aRequestedEditorSurvivesAZeroWidthOrOffscreenDesktopUntilItsPaneGoes() = keysRow {
        live()
        focusPane(8u)
        compose.runOnUiThread { view.softKeyboardRequested = true }
        ime(true)
        val retainedEditor = textEditor()!!
        compose.runOnUiThread { view.layoutParams = view.layoutParams.apply { this.width = 0 } }
        ime(true, height = 302)
        assertSame(retainedEditor, textEditor())
        compose.runOnUiThread { view.layoutParams = view.layoutParams.apply { this.width = 400 } }
        ime(true)
        assertSame(retainedEditor, textEditor())
        val beforeOffscreen = f.repo.saved.viewport!!
        runBlocking { f.owner.setViewport(DesktopViewport(-1000f, 0f, 1f)).await() }
        frame()
        idle(6_000)
        frame()
        assertSame(retainedEditor, textEditor())
        assertFalse(owner.outputSuspended.value)
        val focusedFramePane = owner.frame.value!!.panes.first { it.snapshot.id == 8uL }
        compose.runOnUiThread { focusedFramePane.engine.clear() }
        frame()
        assertNull(textEditor())
        compose.runOnUiThread { focusedFramePane.engine.install(focusedFramePane.snapshot) }
        frame()
        assertNotNull(textEditor())
        assertNotSame(retainedEditor, textEditor())
        runBlocking { f.owner.setViewport(beforeOffscreen).await() }
        frame()
    }

    @Test
    fun aPendingShowInHiddenKeyModeKeepsTheRowWithoutItsKeyboardKey() = keysRow {
        // The keyboard is asked for but hidden: the row stays, and needs no `⌨`.
        live()
        compose.runOnUiThread { view.softKeyboardRequested = true }
        ime(true)
        settings { it.copy(keysWithoutKeyboard = true) }
        ime(false)
        compose.runOnUiThread {
            assertEquals(View.VISIBLE, row().visibility)
            assertEquals(View.GONE, key("Show keyboard").visibility)
        }
        ime(true)
        assertEquals(View.VISIBLE, row().visibility)
    }

    @Test
    fun aRowWithNoKeysStillShows() = keysRow {
        live()
        compose.runOnUiThread { view.softKeyboardRequested = true }
        ime(true)
        settings {
            it.copy(extraKeys = emptyList(), extraKeyRows = 1, extraKeyMacros = emptyList())
        }
        frame()
        assertNull(find(row(), "Terminal key Esc"))
        assertEquals(View.VISIBLE, row().visibility)
    }

    @Test
    fun aRequestedEditorSurvivesFreeformAndOddWindowGeometry() = keysRow {
        // Freeform/split-window geometry, a floating IME, oversized insets and a zero-sized
        // window.
        live()
        compose.runOnUiThread { view.softKeyboardRequested = true }
        ime(true)
        settings { it.copy(wholePixelRows = false) }
        frame()
        val resizedEditor = textEditor()!!
        for ((windowWidth, windowHeight, imeHeight) in
            listOf(
                Triple(80, 120, 120),
                Triple(900, 160, 0),
                Triple(400, 302, 700),
                Triple(900, 600, 200),
                Triple(40, 302, 0),
                Triple(0, 0, 0),
                Triple(400, 302, 120),
            )) {
            compose.runOnUiThread {
                view.layoutParams =
                    view.layoutParams.apply {
                        this.width = windowWidth
                        this.height = windowHeight
                    }
            }
            ime(true, height = imeHeight)
            assertSame("${windowWidth}x$windowHeight ime=$imeHeight", resizedEditor, textEditor())
            assertTrue(view.scene.value.desktop.height >= 0)
        }
    }

    @Test
    fun twoRowsOfKeysThatWouldTakeAllTheTerminalsRoomCompactToOne() = keysRow {
        // With whole-pixel rows, one row leaves the terminal room for its title and two lines.
        live()
        settings { it.copy(wholePixelRows = true) }
        frame()
        ime(true, height = 302 - px(80))
        repeat(3) { frame() }
        compose.runOnUiThread {
            assertEquals(View.VISIBLE, row().visibility)
            assertEquals(px(40), row().height)
            assertEquals(302, view.glView.height)
            assertEquals(px(40), view.scene.value.desktop.height)
            assertTrue(textEditor()!!.isFocused)
        }
    }

    @Test
    fun theDesktopHidesAKeyboardNobodyAskedForAndHidesItAgainAFewTimesAtMost() = keysRow {
        // A closing dialog's field left it up for the terminal's editor: it goes as the window
        // takes the focus back (a real phone's IME hands it over). Android 15 and later hand the
        // keyboard over after that update, so a keyboard that comes up later, with the window
        // focused, goes too. A hide they drop while handing it over (the keyboard still up a
        // moment later) goes again, a few times at most. Robolectric's keyboard never hides by
        // itself. DesktopStateHolderTest shows what else ends the checks.
        live()
        ime(true)
        val beforeHandover = hides()
        windowFocus(true)
        frame()
        frame()
        assertTrue("refocus", hides() > beforeHandover)
        ime(false)
        frame()
        val beforeLateHandover = hides()
        ime(true)
        frame()
        assertTrue("late handover", hides() > beforeLateHandover)
        val beforeRecheck = hides()
        idle(UNASKED_KEYBOARD_RECHECK_MILLIS)
        assertTrue("recheck", hides() > beforeRecheck)
        idle(UNASKED_KEYBOARD_RECHECK_MILLIS * (UNASKED_KEYBOARD_RECHECKS + 2))
        val rechecked = hides()
        assertTrue("each recheck", rechecked - beforeRecheck >= UNASKED_KEYBOARD_RECHECKS)
        idle(UNASKED_KEYBOARD_RECHECK_MILLIS * 2)
        assertEquals("rechecks end", rechecked, hides())
    }

    @Test
    fun aKeyboardThatComesUpWhileADialogHasTheWindowsFocusIsTheDialogs() = keysRow {
        live()
        windowFocus(true)
        frame()
        idle(UNASKED_KEYBOARD_RECHECK_MILLIS * 2)
        val beforeDialog = hides()
        windowFocus(false)
        ime(true)
        frame()
        idle(UNASKED_KEYBOARD_RECHECK_MILLIS * 2)
        assertEquals(beforeDialog, hides())
    }

    @Test
    fun underARouteTheRowGoesAndTheDesktopGivesTheKeyboardOnlyItsRoom() = keysRow {
        // The hidden desktop's keyboard is the route's.
        live()
        watchLayouts()
        compose.runOnUiThread { view.shown = false }
        frame()
        heights.clear()
        ime(true)
        assertEquals(listOf(302 - 120), heights)
        compose.runOnUiThread {
            assertEquals(View.GONE, row().visibility)
            assertEquals(302 - 120, view.scene.value.desktop.height)
            view.shown = true
        }
        frame()
        assertEquals(View.VISIBLE, row().visibility)
    }

    @Test
    fun anOpenDrawerLeavesTheRowShowingButInert() = keysRow {
        live()
        ime(true)
        compose.runOnUiThread { view.popups.drawer.open = true }
        frame()
        assertEquals(View.VISIBLE, row().visibility)
        assertFalse(compose.runOnUiThread { key("Terminal key Esc").isEnabled })
        compose.runOnUiThread { view.popups.drawer.open = false }
        frame()
        assertTrue(compose.runOnUiThread { key("Terminal key Esc").isEnabled })
    }

    @Test
    fun aMacrosKeyTypesItsTextIntoTheFocusedPaneUnbracketedWithALineBreakAsEnter() = keysRow {
        live()
        ime(true)
        focusPane(8u)
        val pastes = compose.runOnUiThread { connection.pastes.size }
        settings {
            it.copy(
                extraKeys = listOf("esc", "macro_1"),
                extraKeyRows = 1,
                extraKeyMacros = listOf(SavedMacro("macro_1", "gs", "git status\n")),
            )
        }
        frame()
        compose.runOnUiThread {
            key("Macro gs").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)
        }
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread { connection.pastes.size } == pastes + 1
        }
        compose.runOnUiThread {
            connection.pastes.last().let {
                assertEquals(
                    Triple(8uL, "git status\r", false),
                    Triple(it.paneId, it.bytes.decodeToString(), it.bracketed),
                )
            }
        }
    }

    @Test
    fun itsEditorKeyOpensTheEditorWhichCoversTheRowUntilItCloses() = keysRow {
        live()
        ime(true)
        compose.runOnUiThread { key("Edit extra keys").performClick() }
        compose.onNodeWithText("Extra keys editor").assertExists()
        frame()
        assertEquals(View.GONE, row().visibility)
        compose.onNodeWithText("Cancel").performClick()
        frame()
        assertEquals(View.VISIBLE, row().visibility)
    }

    @Test
    fun withKeysWhileTheKeyboardIsHiddenTheRowStaysAndItsKeyboardKeyAsksForIt() = keysRow {
        // With Keys while the keyboard is hidden (on by default, off in these fixtures), the row
        // stays as the keyboard hides, the desktop keeping its size, with `⌨` after `…`, and a
        // modifier latched; inert while the drawer is open, as the keys, `⌨` asks for the
        // keyboard, and goes once it's asked for.
        live()
        focusPane(8u)
        settings { it.copy(extraKeyRows = 1) }
        ime(true)
        watchLayouts()
        settings { it.copy(keysWithoutKeyboard = true) }
        frame()
        compose.runOnUiThread {
            assertEquals(View.GONE, key("Show keyboard").visibility)
            key("Control modifier").performClick()
        }
        heights.clear()
        ime(false)
        assertEquals(LatchState.NEXT_KEY, latch(8uL).state(TerminalModifier.CTRL))
        compose.runOnUiThread {
            assertEquals(View.VISIBLE, row().visibility)
            assertEquals(302 - px(40), row().top)
            assertEquals(View.VISIBLE, key("Show keyboard").visibility)
            assertEquals(px(40), key("Show keyboard").width)
            assertEquals(key("Edit extra keys").right, key("Show keyboard").left)
        }
        assertEquals(listOf(302 - px(40)), heights)
        assertFalse(compose.runOnUiThread { view.softKeyboardRequested })
        compose.runOnUiThread { view.popups.drawer.open = true }
        frame()
        compose.runOnUiThread {
            assertFalse(key("Show keyboard").isEnabled)
            key("Show keyboard").performClick()
        }
        assertFalse(compose.runOnUiThread { view.softKeyboardRequested })
        compose.runOnUiThread { view.popups.drawer.open = false }
        frame()
        compose.runOnUiThread { key("Show keyboard").performClick() }
        frame()
        assertTrue(compose.runOnUiThread { view.softKeyboardRequested })
        compose.runOnUiThread { assertEquals(View.GONE, key("Show keyboard").visibility) }
        ime(true)
        compose.runOnUiThread { assertEquals(View.GONE, key("Show keyboard").visibility) }
    }

    @Test
    fun clearingTheFocusHidesTheRowAndItsLatchThoughTheKeyboardStillShows() = keysRow {
        // The surface stays as it was, and the desktop is laid out once, down to the keyboard.
        // With the keyboard hidden and no tile focused, there's no row (the report's: "with a
        // tile focused"), and the surface stays still.
        live()
        focusPane(8u)
        settings { it.copy(extraKeyRows = 1, keysWithoutKeyboard = true) }
        compose.runOnUiThread { view.softKeyboardRequested = true }
        ime(true)
        compose.runOnUiThread { key("Control modifier").performClick() }
        frame()
        assertEquals(LatchState.NEXT_KEY, latch(8uL).state(TerminalModifier.CTRL))
        watchLayouts()
        clearFocus()
        assertEquals(View.GONE, row().visibility)
        assertEquals(ModifierLatch(), latch(8uL))
        assertEquals(emptyList<Int>(), surfaces)
        assertEquals(listOf(302 - 120), heights)
        heights.clear()
        ime(false)
        assertEquals(listOf(302), heights)
        assertEquals(View.GONE, row().visibility)
        assertEquals(emptyList<Int>(), surfaces)
    }

    @Test
    fun aTileLocatedFromConnectionsFitsWholeAboveTheRowItThenHas() = keysRow {
        // The surface stays as it was.
        live()
        settings { it.copy(extraKeyRows = 1, keysWithoutKeyboard = true) }
        frame()
        clearFocus()
        watchLayouts()
        locateB()
        val fit =
            DesktopViewport.fit(
                    listOf(TileRect(220f, 0f, 180f, 240f)),
                    400f / dp,
                    (302 - px(40)) / dp,
                )
                .zoom
        assertNotEquals(
            DesktopViewport.fit(listOf(TileRect(220f, 0f, 180f, 240f)), 400f / dp, 302f / dp).zoom,
            fit,
        )
        assertEquals(DesktopViewport(220f, 0f, fit), f.repo.saved.viewport)
        compose.runOnUiThread {
            assertEquals(View.VISIBLE, row().visibility)
            assertTrue(key("Show keyboard").isEnabled)
        }
        assertEquals(listOf(302 - px(40)), heights)
        assertEquals(emptyList<Int>(), surfaces)
    }

    @Test
    fun aPanelOrAnotherRouteOverTheFocusedTileHidesTheRowAndKeepsItsRoom() = keysRow {
        // So the desktop under it stays.
        live()
        settings { it.copy(extraKeyRows = 1, keysWithoutKeyboard = true) }
        frame()
        watchLayouts()
        compose.runOnUiThread { view.popups.keyEditor = true }
        frame()
        assertEquals(View.GONE, row().visibility)
        compose.runOnUiThread { view.popups.keyEditor = false }
        frame()
        assertEquals(View.VISIBLE, row().visibility)
        compose.runOnUiThread { view.shown = false }
        frame()
        compose.runOnUiThread {
            assertEquals(View.GONE, row().visibility)
            assertEquals(302 - px(40), view.scene.value.desktop.height)
            view.shown = true
        }
        frame()
        assertEquals(View.VISIBLE, row().visibility)
        assertEquals(emptyList<Int>(), heights)
    }

    @Test
    fun theBottomEdgesPullOpensTheKeyboardFromJustAboveTheRow() = keysRow {
        live()
        settings { it.copy(extraKeyRows = 1, keysWithoutKeyboard = true) }
        frame()
        clearFocus()
        locateB()
        watchLayouts()
        val edge = 302f - px(40) - 10f
        touchView(view, MotionEvent.ACTION_DOWN, Triple(0, 200f, edge))
        idle(350)
        touchView(view, MotionEvent.ACTION_MOVE, Triple(0, 200f, edge - 80f))
        touchView(view, MotionEvent.ACTION_UP, Triple(0, 200f, edge - 80f))
        frame()
        assertTrue(compose.runOnUiThread { view.softKeyboardRequested })
        // Asked for and not yet up, the keyboard leaves the desktop as it was, under a route too.
        compose.runOnUiThread { view.shown = false }
        frame()
        compose.runOnUiThread {
            assertEquals(View.GONE, row().visibility)
            assertEquals(302 - px(40), view.scene.value.desktop.height)
            view.shown = true
        }
        frame()
        assertEquals(View.VISIBLE, row().visibility)
        assertEquals(emptyList<Int>(), heights)
    }

    /** Counts the requests to hide the soft keyboard. */
    @Implements(InputMethodManager::class)
    class HideCountingInputMethodManager : ShadowInputMethodManager() {
        @Implementation
        public override fun hideSoftInputFromWindow(
            windowToken: IBinder?,
            flags: Int,
            resultReceiver: ResultReceiver?,
        ): Boolean {
            hides++
            return super.hideSoftInputFromWindow(windowToken, flags, resultReceiver)
        }

        companion object {
            var hides = 0
        }
    }

    /** Runs [block] on a fresh [KeysRow] desktop, and releases it after. */
    private fun keysRow(block: KeysRow.() -> Unit) {
        val desktop = KeysRow()
        try {
            desktop.block()
        } finally {
            desktop.close()
        }
    }

    /** The soft keyboard's insets: up and [height] high, or not. */
    private fun imeInsets(visible: Boolean, height: Int) =
        WindowInsets.Builder()
            .setInsets(
                WindowInsets.Type.ime(),
                android.graphics.Insets.of(0, 0, 0, if (visible) height else 0),
            )
            .setVisible(WindowInsets.Type.ime(), visible)
            .build()

    /**
     * Tile a focused, split into panes 7 and 8 (with no saved grid), with tile b, on a 400 by 302
     * desktop ([start]); and what a case does with its extra-keys row. The fixtures turn Keys while
     * the keyboard is hidden off.
     */
    private inner class KeysRow {
        val f =
            SavedWorkspaceFixture(
                desktopCollection().let {
                    it.copy(tiles = it.tiles.map { tile -> tile.copy(grid = null) })
                },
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
        lateinit var owner: TerminalController
        lateinit var engines: Map<ULong, TerminalEngine>
        val dp = activity.get().resources.displayMetrics.density
        private val layouts = CoroutineScope(Dispatchers.Main.immediate)

        /** Each desktop height the desktop lays out, once [watchLayouts] starts. */
        val heights = mutableListOf<Int>()

        /** Each GL surface height that a layout changes it to, once [watchLayouts] starts. */
        val surfaces = mutableListOf<Int>()

        /** Session 42's connection, tile a's. */
        val connection
            get() = f.raw.connections.first { it.snapshots.first().sessionId == 42uL }

        /** Shows the desktop, before its workspace loads. */
        fun start() = compose.runOnUiThread {
            view = testDesktopView(activity.get(), f.owner)
            activity
                .get()
                .setContentView(
                    FrameLayout(activity.get()).apply {
                        addView(view, FrameLayout.LayoutParams(400, 302))
                    },
                )
            view.shown = true
        }

        /** Loads the workspace. */
        fun load() {
            compose.runOnUiThread { f.owner.foregroundEntry(deliberate = false) }
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.owner.state.value.saved != null
            }
        }

        /** Starts, loads, and connects both tiles. */
        fun live() {
            start()
            load()
            compose.runOnUiThread { f.owner.resume() }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            owner = f.owner.controller("a")!!
            engines = owner.frame.value!!.panes.associate { it.snapshot.id to it.engine }
        }

        fun close() {
            layouts.cancel()
            compose.runOnIdle {
                if (::view.isInitialized) view.release()
                activity.get().setContent {}
                f.close()
            }
        }

        fun frame() = idle(40)

        fun px(dps: Int) = Math.round(dps * dp)

        /** The soft keyboard's insets as a device delivers them, in a traversal that lays out. */
        fun ime(visible: Boolean, height: Int = 120) {
            compose.runOnUiThread {
                val root = activity.get().window.decorView
                root.dispatchApplyWindowInsets(imeInsets(visible, height))
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY),
                )
                root.layout(root.left, root.top, root.right, root.bottom)
            }
            frame()
            frame()
        }

        fun settings(change: (SavedPreferences) -> SavedPreferences) = runBlocking {
            assertTrue(f.owner.settings.update(change).await())
        }

        fun row() = view.extraKeysRow

        fun find(v: View, description: String): View? =
            if (v.contentDescription == description) v
            else
                (v as? ViewGroup)?.let { g ->
                    (0 until g.childCount).firstNotNullOfOrNull {
                        find(g.getChildAt(it), description)
                    }
                }

        fun key(description: String): View = compose.runOnUiThread { find(row(), description)!! }

        fun node(description: String) = compose.runOnUiThread {
            key(description).createAccessibilityNodeInfo()
        }

        fun touchKey(description: String, action: Int, x: Float = 5f, y: Float = 5f) =
            touchView(key(description), action, Triple(0, x, y))

        fun sent() = compose.runOnUiThread {
            connection.inputs.map { it.first to it.second.toList() }
        }

        /** The Up key's presses that reached the terminal: each sends one `A`. */
        fun ups() = sent().flatMap { it.second }.count { it == 'A'.code.toByte() }

        fun latch(pane: ULong) = compose.runOnUiThread {
            engines.getValue(pane).modifierLatch.value
        }

        /** Waits for the terminal to have taken [inputs] inputs, and no more. */
        fun settle(inputs: Int) {
            compose.waitUntil(2_000) {
                frame()
                sent().size >= inputs
            }
            frame()
            assertEquals(inputs, sent().size)
        }

        fun focusPane(pane: ULong) {
            compose.runOnUiThread { owner.focusPane(pane) }
            compose.waitUntil(2_000) {
                frame()
                owner.engine === engines.getValue(pane)
            }
            frame()
        }

        /**
         * Records each new desktop height as it's laid out ([heights]): the collector runs on the
         * main thread at once, so it sees every area the desktop publishes. Records the GL
         * surface's height changes too ([surfaces]).
         */
        fun watchLayouts() = compose.runOnUiThread {
            layouts.launch {
                view.scene
                    .map { it.desktop }
                    .distinctUntilChanged()
                    .drop(1)
                    .collect {
                        heights += it.height
                    }
            }
            view.glView.addOnLayoutChangeListener { v, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (bottom - top != oldBottom - oldTop) surfaces += v.height
            }
        }

        /**
         * The window taking the focus or losing it. Robolectric never gives the window focus: the
         * window's change is dispatched here as the device's window does.
         */
        fun windowFocus(focused: Boolean) = compose.runOnUiThread {
            ViewTreeObserver::class
                .java
                .getDeclaredMethod("dispatchOnWindowFocusChange", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(view.viewTreeObserver, focused)
        }

        /**
         * The requests to hide the keyboard, the GL view's own included, so one of the desktop's
         * hides may count twice. Robolectric's keyboard stays up through them.
         */
        fun hides() = compose.runOnUiThread { HideCountingInputMethodManager.hides }

        /** A tap on the desktop between the tiles, which clears the focus. */
        fun clearFocus() {
            touchView(view, MotionEvent.ACTION_DOWN, Triple(0, 200f, 30f))
            touchView(view, MotionEvent.ACTION_UP, Triple(0, 200f, 30f))
            compose.waitUntil(2_000) {
                frame()
                f.repo.saved.focusedTileId == null
            }
            frame()
        }

        /**
         * Locates tile b from the drawer's Open tiles, which focuses it and fits it above the row.
         */
        fun locateB() {
            compose.runOnUiThread { view.popups.drawer.open = true }
            frame()
            compose
                .onNode(
                    SemanticsMatcher("tile b's row") {
                        SemanticsProperties.TestTag.let { tag ->
                            tag in it.config && it.config[tag].startsWith("Tile b:")
                        }
                    },
                )
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(2_000) {
                frame()
                f.repo.saved.focusedTileId == "b" && f.repo.saved.viewport?.x == 220f
            }
            frame()
        }
    }
}
