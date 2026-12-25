package com.tntmux.feature.desktop

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.key
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.test.bottom
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.height
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.left
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.right
import androidx.compose.ui.test.top
import androidx.compose.ui.test.width
import com.tntmux.core.connections.CreatedWindow
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.TmuxTargetService
import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.SHORTCUT_ALT
import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SavedKeyBinding
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.key
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.testing.writeOutput
import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.TmuxManageKind
import com.tntmux.core.workspace.manage
import com.tntmux.core.workspace.run
import com.tntmux.terminal.termlib.deadKeysForTesting
import com.tntmux.terminal.termlib.keyHandlersForTesting
import com.tntmux.terminal.termlib.setTerminalKeyLookupForTesting
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** Real Compose semantics/actions on one pinned, offline local Android runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class DesktopClipboardAndKeyboardTest : DesktopComposeHostTest() {
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDesktopsTerminalsShowTheirPendingDeadKeys() {
        // Each terminal on the desktop draws its emulator's pending dead key at its cursor, from
        // the emulator's key
        // handler (glDeadKeysDrawWhereTheCanvasRendererDrawsThem checks the drawing). Tile a is
        // split into panes 7 and
        // 8.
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
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }
        fun dead() = compose.runOnUiThread {
            view!!.glView.deadKeysForTesting().filter { it != 0 }
        }
        fun typed() =
            f.raw.connections
                .first { it.snapshots.first().sessionId == 42uL }
                .inputs
                .flatMap { it.second.toList() }
                .toByteArray()
                .decodeToString()
        // E is a dead acute accent in this layout, and Q has no character. Each key handler a key
        // reaches has it.
        val layout: (Int, Int) -> Int? = { keyCode, _ ->
            when (keyCode) {
                android.view.KeyEvent.KEYCODE_E ->
                    0xB4 or android.view.KeyCharacterMap.COMBINING_ACCENT
                android.view.KeyEvent.KEYCODE_Q -> 0
                else -> null
            }
        }
        fun key(code: Int) = compose.runOnUiThread {
            val editor = textEditor()!!
            editor.setTerminalKeyLookupForTesting(layout)
            editor.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
            editor.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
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
            // E sends nothing and shows on a's terminal.
            assertEquals(emptyList<Int>(), dead())
            key(android.view.KeyEvent.KEYCODE_E)
            assertEquals(listOf(0xB4), dead())
            // A new text size's terminal on the same emulator keeps it. (Both tiles stay whole on
            // the desktop, so typing into
            // either never moves the camera to its cursor.)
            runBlocking {
                assertTrue(f.owner.setViewport(DesktopViewport(0f, 0f, 0.9f)).await())
            }
            frame()
            assertEquals(listOf(0xB4), dead())
            // The next key composes with it and clears it.
            key(android.view.KeyEvent.KEYCODE_A)
            assertEquals(emptyList<Int>(), dead())
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                typed() == "á"
            }
            // The IME's text leaves the dead key pending for the next key, since termlib's key
            // handler keeps it.
            key(android.view.KeyEvent.KEYCODE_E)
            compose.runOnUiThread {
                assertTrue(
                    textEditor()!!.onCreateInputConnection(EditorInfo())!!.commitText("x", 1),
                )
            }
            assertEquals(listOf(0xB4), dead())
            // A modifier alone leaves it for the key it modifies (dead acute, then Shift+E: É); A
            // composes `á`.
            key(android.view.KeyEvent.KEYCODE_SHIFT_LEFT)
            assertEquals(listOf(0xB4), dead())
            key(android.view.KeyEvent.KEYCODE_A)
            assertEquals(emptyList<Int>(), dead())
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                typed() == "áxá"
            }
            // In terminal mode the IME's keys reach the handler directly, past the editor: it
            // reports every change,
            // a key with no character dropping the accent too.
            fun imeKey(code: Int) = compose.runOnUiThread {
                val editor = textEditor()!!
                editor.setTerminalKeyLookupForTesting(layout)
                val connection = editor.onCreateInputConnection(EditorInfo())!!
                connection.sendKeyEvent(
                    android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code),
                )
                connection.sendKeyEvent(
                    android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code),
                )
            }
            imeKey(android.view.KeyEvent.KEYCODE_E)
            assertEquals(listOf(0xB4), dead())
            imeKey(android.view.KeyEvent.KEYCODE_Q)
            assertEquals(emptyList<Int>(), dead())
            // Each terminal keeps its own dead key, shown at its cursor while another terminal
            // takes keys. Each
            // emulator has one handler.
            val handlers = compose.runOnUiThread { view!!.glView.keyHandlersForTesting() }
            key(android.view.KeyEvent.KEYCODE_E)
            compose.runOnUiThread { f.owner.focus("b") }
            frame()
            assertEquals(listOf(0xB4), dead())
            key(android.view.KeyEvent.KEYCODE_E)
            assertEquals(listOf(0xB4, 0xB4), dead())
            compose.runOnUiThread { f.owner.focus("a") }
            frame()
            key(android.view.KeyEvent.KEYCODE_A)
            assertEquals(listOf(0xB4), dead())
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                typed() == "áxáá"
            }
            assertEquals(
                "a's handler again, and b's once",
                handlers + 1,
                compose.runOnUiThread { view!!.glView.keyHandlersForTesting() },
            )
            // So does each pane of a split tile.
            val a = f.owner.controller("a")!!
            compose.runOnUiThread { a.focusPane(8u) }
            compose.waitUntil(2_000) {
                frame()
                (a.state.value as? TerminalUiState.Live)?.paneId == 8uL
            }
            frame()
            key(android.view.KeyEvent.KEYCODE_E)
            assertEquals(listOf(0xB4, 0xB4), dead())
            compose.runOnUiThread { a.focusPane(7u) }
            compose.waitUntil(2_000) {
                frame()
                (a.state.value as? TerminalUiState.Live)?.paneId == 7uL
            }
            frame()
            assertEquals(listOf(0xB4, 0xB4), dead())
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
    fun extraKeysStepBetweenTheWindowsOfTheFocusedSession() = actionKeys {
        press("Next tmux window")
        compose.waitUntil(2_000) {
            frame()
            a.binding.value?.windowId == 92uL
        }
        press("Previous tmux window")
        compose.waitUntil(2_000) {
            frame()
            a.binding.value?.windowId == 2uL
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aPendingWindowSwitchIgnoresFurtherStepsUntilTheSaveCompletes() = actionKeys {
        compose.runOnUiThread {
            f.repo.gateOnWrite = f.repo.writes + 1
            f.repo.writeGate = CompletableDeferred()
        }
        compose.runOnUiThread {
            assertTrue("the shortcut's", shortcut(BindingAction.NEXT_WINDOW))
            shortcut(BindingAction.NEXT_WINDOW)
        }
        compose.waitUntil(2_000) {
            frame()
            a.windowSwitch.value.pending &&
                compose.runOnUiThread { !key("Previous tmux window").isEnabled }
        }
        assertEquals(View.VISIBLE, view.extraKeysRow.visibility)
        run(BindingAction.PREVIOUS_WINDOW)
        compose.runOnUiThread { f.repo.writeGate!!.complete(Unit) }
        compose.waitUntil(2_000) {
            frame()
            a.binding.value?.windowId == 92uL && !a.windowSwitch.value.pending
        }
        idle(200)
        compose.runOnUiThread { assertTrue(key("Previous tmux window").isEnabled) }
        assertEquals(92uL, a.binding.value?.windowId)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun windowShortcutsWaitForPaneEditsAndPassThroughPanels() = actionKeys {
        press("Next tmux window")
        compose.waitUntil(2_000) {
            frame()
            a.binding.value?.windowId == 92uL
        }
        compose.runOnUiThread { connection.swaps.gate = CompletableDeferred() }
        run(BindingAction.ZOOM_PANE)
        compose.waitUntil(2_000) {
            frame()
            a.paneEditUpdate.value.pending
        }
        run(BindingAction.PREVIOUS_WINDOW)
        compose.runOnUiThread {
            connection.swaps.gate!!.complete(Unit)
            connection.swaps.gate = null
        }
        compose.waitUntil(2_000) {
            frame()
            !a.paneEditUpdate.value.pending
        }
        compose.runOnUiThread { view.popups.keyEditor = true }
        frame()
        assertFalse(
            "a covering editor takes no shortcut",
            compose.runOnUiThread { shortcut(BindingAction.PREVIOUS_WINDOW) },
        )
        idle(200)
        compose.runOnUiThread { view.popups.keyEditor = false }
        frame()
        assertEquals(92uL, a.binding.value?.windowId)
        assertEquals(
            listOf("zoom 92/109"),
            compose.runOnUiThread { connection.swaps.edits.toList() },
        )
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aSuspendedTileIgnoresWindowStepsAndResumesWithoutAnError() = actionKeys {
        press("Next tmux window")
        compose.waitUntil(2_000) {
            frame()
            a.binding.value?.windowId == 92uL
        }
        compose.runOnUiThread { f.owner.setViewport(DesktopViewport(-1000f, 0f, 1f)) }
        compose.waitUntil(3_000) {
            idle(1_000)
            frame()
            a.outputSuspended.value
        }
        run(BindingAction.PREVIOUS_WINDOW)
        idle(200)
        compose.runOnUiThread { f.owner.setViewport(DesktopViewport()) }
        compose.waitUntil(3_000) {
            frame()
            !a.outputSuspended.value && a.state.value is TerminalUiState.Live
        }
        assertEquals(92uL, a.binding.value?.windowId)
        assertNull(f.owner.state.value.error)
        run(BindingAction.PREVIOUS_WINDOW)
        compose.waitUntil(2_000) {
            frame()
            a.binding.value?.windowId == 2uL
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun extraKeysSplitAndZoomTheFocusedPane() = actionKeys {
        for (action in
            listOf(
                "Split the pane side by side",
                "Split the pane above and below",
                "Zoom the pane, or unzoom it",
            )) {
            val edits = compose.runOnUiThread { connection.swaps.edits.size }
            press(action)
            compose.waitUntil(2_000) {
                frame()
                compose.runOnUiThread { connection.swaps.edits.size } == edits + 1 &&
                    !a.paneEditUpdate.value.pending
            }
        }
        assertEquals(
            listOf("split 2/7/beside", "split 2/7/below", "zoom 2/7"),
            compose.runOnUiThread { connection.swaps.edits.toList() },
        )
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aHardwarePrefixPassesModifiersAndSystemKeysAndHandlesItsNextKey() = actionKeys {
        assertTrue(hw(android.view.KeyEvent.KEYCODE_B, ctrl))
        assertFalse(
            "its release passes",
            hw(android.view.KeyEvent.KEYCODE_B, ctrl, android.view.KeyEvent.ACTION_UP),
        )
        assertFalse(
            "a modifier alone keeps it armed",
            hw(android.view.KeyEvent.KEYCODE_SHIFT_LEFT, shift),
        )
        assertFalse(
            "a system key passes, and keeps it armed",
            hw(android.view.KeyEvent.KEYCODE_VOLUME_UP),
        )
        assertTrue(hw(android.view.KeyEvent.KEYCODE_5, shift))
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread { connection.swaps.edits.lastOrNull() } == "split 2/7/beside" &&
                !a.paneEditUpdate.value.pending
        }
        // Ctrl+B twice sends it through; an unbound key after it is dropped, and the next goes
        // on.
        assertTrue(hw(android.view.KeyEvent.KEYCODE_B, ctrl))
        assertFalse(hw(android.view.KeyEvent.KEYCODE_B, ctrl))
        assertTrue(hw(android.view.KeyEvent.KEYCODE_B, ctrl))
        assertTrue(hw(android.view.KeyEvent.KEYCODE_Q))
        assertFalse(hw(android.view.KeyEvent.KEYCODE_Q))
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun prefixChordsOpenThePaletteAndConfirmKillingAPane() = actionKeys {
        assertTrue(hw(android.view.KeyEvent.KEYCODE_B, ctrl))
        assertTrue(hw(android.view.KeyEvent.KEYCODE_SEMICOLON, shift))
        assertTrue(compose.runOnUiThread { view.popups.palette })
        compose.runOnUiThread { view.popups.palette = false }
        frame()
        assertTrue(hw(android.view.KeyEvent.KEYCODE_B, ctrl))
        assertTrue(hw(android.view.KeyEvent.KEYCODE_X))
        assertEquals(
            TmuxManageKind.KILL_PANE,
            compose.runOnUiThread { view.popups.manage!!.kind },
        )
        compose.runOnUiThread { view.popups.manage = null }
        frame()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aFailedNewWindowAppearsOnTheDesktopUntilTheWorkspaceChanges() = actionKeys {
        press("New tmux window in a new tile")
        compose.waitUntil(2_000) {
            frame()
            created.isNotEmpty() && compose.runOnUiThread { view.scene.value.error } != null
        }
        assertEquals(listOf("42 ''"), created)
        assertEquals("refused here", compose.runOnUiThread { view.scene.value.error })
        assertNull(picker.state.value.error)
        compose.runOnUiThread { f.owner.setViewport(DesktopViewport(0f, 0f, 0.9f)) }
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread { view.scene.value.error } == null
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun nextTileStopsAtTheLastFullscreenTileAndRestoresItFocused() = actionKeys {
        press("Fullscreen, or restore")
        compose.waitUntil(2_000) {
            frame()
            saved().fullscreenTileId == "a"
        }
        press("Next tile")
        compose.waitUntil(3_000) {
            frame()
            saved().fullscreenTileId == "b"
        }
        run(BindingAction.NEXT_TILE)
        idle(300)
        assertEquals("b", saved().fullscreenTileId)
        press("Fullscreen, or restore")
        compose.waitUntil(2_000) {
            frame()
            saved().fullscreenTileId == null && saved().focusedTileId == "b"
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aSingleWindowSessionIgnoresANextWindowShortcut() = actionKeys {
        press("Next tile")
        compose.waitUntil(2_000) {
            frame()
            saved().focusedTileId == "b"
        }
        val b = f.owner.controller("b")!!.binding.value
        run(BindingAction.NEXT_WINDOW)
        idle(200)
        assertEquals(b, f.owner.controller("b")!!.binding.value)
        assertEquals("b", saved().focusedTileId)
        assertNull(f.owner.state.value.error)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aPrefixChordBelongsToTheTileThatArmedIt() = actionKeys {
        press("Next tile")
        compose.waitUntil(2_000) {
            frame()
            saved().focusedTileId == "b"
        }
        assertTrue(hw(android.view.KeyEvent.KEYCODE_B, ctrl))
        press("Previous tile")
        compose.waitUntil(2_000) {
            frame()
            saved().focusedTileId == "a"
        }
        frame()
        assertFalse(hw(android.view.KeyEvent.KEYCODE_C))
        assertTrue(created.isEmpty())
        // a takes chords of its own.
        assertTrue(hw(android.view.KeyEvent.KEYCODE_B, ctrl))
        assertTrue(hw(android.view.KeyEvent.KEYCODE_SEMICOLON, shift))
        assertTrue(compose.runOnUiThread { view.popups.palette })
        compose.runOnUiThread { view.popups.palette = false }
        frame()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aTileShortcutBringsAnOffscreenTileIntoView() = actionKeys {
        compose.runOnUiThread { f.owner.setViewport(DesktopViewport(0f, 0f, 2f)) }
        compose.waitUntil(2_000) {
            frame()
            saved().viewport?.zoom == 2f
        }
        press("Next tile")
        compose.waitUntil(2_000) {
            frame()
            saved().focusedTileId == "b" && saved().viewport?.x == 220f
        }
        press("Previous tile")
        compose.waitUntil(2_000) {
            frame()
            saved().focusedTileId == "a" && saved().viewport?.x == 0f
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun togglingTheKeyboardOrHidingTheDesktopDisarmsAPrefix() = actionKeys {
        val requested = compose.runOnUiThread { view.softKeyboardRequested }
        assertTrue(hw(android.view.KeyEvent.KEYCODE_B, ctrl))
        press("Show or hide the keyboard")
        assertEquals(!requested, compose.runOnUiThread { view.softKeyboardRequested })
        assertFalse(hw(android.view.KeyEvent.KEYCODE_C))
        assertTrue(hw(android.view.KeyEvent.KEYCODE_B, ctrl))
        compose.runOnUiThread {
            view.shown = false
            view.shown = true
        }
        frame()
        assertFalse(hw(android.view.KeyEvent.KEYCODE_C))
        assertTrue(created.isEmpty())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun thePaletteShortcutOpensThePalette() = actionKeys {
        run(BindingAction.PALETTE)
        assertTrue(compose.runOnUiThread { view.popups.palette })
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun pasteAndClearFocusActionsWorkFromExtraKeysAndShortcuts() =
        actionKeys(splitSecond = true) {
            val clipboard = activity.get().getSystemService(ClipboardManager::class.java)!!
            compose.runOnUiThread {
                clipboard.setPrimaryClip(ClipData.newPlainText("text", "from extra key"))
            }
            // Scroll back into history first so Paste verifies snapping the active pane back to
            // live.
            val paneId = (a.state.value as TerminalUiState.Live).paneId
            runBlocking {
                a.frame.value!!
                    .panes
                    .single()
                    .engine
                    .writeOutput(("\r\n".repeat(30) + "\u001b[1;40Hhello world").toByteArray())
            }
            compose.waitUntil(3_000) {
                frame()
                compose.runOnUiThread {
                    view.tileHistoriesForTesting().getValue(paneId).maxScrollback >= 5
                }
            }
            compose.runOnUiThread {
                val history = view.tileHistoriesForTesting().getValue(paneId)
                history.scrollBy(5)
                assertTrue(history.scrollbackPosition > 0)
                clipboard.setPrimaryClip(ClipData.newPlainText("text", ""))
            }
            // An empty clipboard does not paste and preserves scrollback position.
            run(BindingAction.PASTE)
            frame()
            compose.runOnUiThread {
                assertTrue(view.tileHistoriesForTesting().getValue(paneId).scrollbackPosition > 0)
                clipboard.setPrimaryClip(ClipData.newPlainText("text", "from extra key"))
            }
            press("Paste clipboard")
            compose.waitUntil(2_000) {
                frame()
                connection.pastes.any { it.bytes.decodeToString() == "from extra key" }
            }
            compose.runOnUiThread {
                assertEquals(0, view.tileHistoriesForTesting().getValue(paneId).scrollbackPosition)
            }

            // Hardware shortcut paste clears an active selection before pasting.
            val panes = compose.runOnUiThread { view.scene.value.tiles.getValue("a").panes!! }
            val paneRect = panes.panes.single()
            val tapX = paneRect.left + panes.cellWidth * 41.5f
            val tapY = paneRect.top + panes.cellHeight * 0.5f
            touchView(view, android.view.MotionEvent.ACTION_DOWN, Triple(0, tapX, tapY))
            touchView(view, android.view.MotionEvent.ACTION_UP, Triple(0, tapX, tapY))
            frame()
            touchView(view, android.view.MotionEvent.ACTION_DOWN, Triple(0, tapX, tapY))
            touchView(view, android.view.MotionEvent.ACTION_UP, Triple(0, tapX, tapY))
            compose.waitUntil(2_000) {
                frame()
                compose.runOnUiThread { view.popups.selection != null }
            }
            compose.runOnUiThread {
                clipboard.setPrimaryClip(ClipData.newPlainText("text", "from shortcut"))
            }
            run(BindingAction.PASTE)
            compose.waitUntil(2_000) {
                frame()
                connection.pastes.any { it.bytes.decodeToString() == "from shortcut" }
            }
            assertNull(compose.runOnUiThread { view.popups.selection })

            // Paste is ignored during pane edit mode (switch to the split second window so pane
            // edit
            // can enter Rearrange).
            run(BindingAction.NEXT_WINDOW)
            compose.waitUntil(2_000) {
                frame()
                a.binding.value?.windowId == 92uL && a.frame.value?.panes?.size == 2
            }
            val pastesBeforeEdit = connection.pastes.size
            compose.runOnUiThread {
                a.setPaneEditMode(PaneEditMode.REARRANGE)
                clipboard.setPrimaryClip(ClipData.newPlainText("text", "blocked in edit"))
            }
            frame()
            assertEquals(PaneEditMode.REARRANGE, a.paneEditMode.value)
            run(BindingAction.PASTE)
            idle(200)
            assertEquals(pastesBeforeEdit, connection.pastes.size)
            compose.runOnUiThread { a.setPaneEditMode(PaneEditMode.NONE) }
            frame()

            // Clear tile focus from the extra-keys row unfocuses and exits fullscreen.
            runBlocking { assertTrue(f.owner.fullscreen("a").await()) }
            frame()
            assertEquals("a", saved().fullscreenTileId)
            press("Clear tile focus")
            compose.waitUntil(2_000) {
                frame()
                saved().focusedTileId == null && saved().fullscreenTileId == null
            }

            // Hardware shortcut clear focus works too.
            runBlocking { assertTrue(f.owner.focus("b").await()) }
            frame()
            assertEquals("b", saved().focusedTileId)
            run(BindingAction.CLEAR_FOCUS)
            compose.waitUntil(2_000) {
                frame()
                saved().focusedTileId == null && saved().fullscreenTileId == null
            }
        }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun tileShortcutsAndPrefixChordsIgnoreAnUnfocusedDesktop() = actionKeys {
        runBlocking { assertTrue(f.owner.clearFocus().await()) }
        frame()
        // No tile is focused: a tile's actions do nothing and issue no redundant workspace writes.
        val edits = compose.runOnUiThread { connection.swaps.edits.size }
        val pastesBefore = connection.pastes.size
        val writesBefore = f.repo.writes
        for (action in
            listOf(
                BindingAction.NEXT_WINDOW,
                BindingAction.SPLIT_BESIDE,
                BindingAction.ZOOM_PANE,
                BindingAction.NEW_WINDOW,
                BindingAction.NEXT_TILE,
                BindingAction.FULLSCREEN,
                BindingAction.PASTE,
                BindingAction.CLEAR_FOCUS,
            )) run(action)
        idle(300)
        assertNull(saved().focusedTileId)
        assertNull(saved().fullscreenTileId)
        assertEquals(edits, compose.runOnUiThread { connection.swaps.edits.size })
        assertEquals(pastesBefore, connection.pastes.size)
        assertEquals(writesBefore, f.repo.writes)
        assertTrue(created.isEmpty())
        // Nor is there a prefix chord: Ctrl+B and the key after it pass by.
        assertFalse(hw(android.view.KeyEvent.KEYCODE_B, ctrl))
        assertFalse(hw(android.view.KeyEvent.KEYCODE_C))
        assertTrue(created.isEmpty())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun remoteCopyArrivingDuringFocusSwitchGraceStillWritesClipboard() = actionKeys {
        val clipboard = activity.get().getSystemService(ClipboardManager::class.java)!!
        val engineA = a.frame.value!!.panes.single().engine
        val engineB = f.owner.controller("b")!!.frame.value!!.panes.single().engine
        fun emitOsc52(engine: com.tntmux.core.workspace.TerminalEngine, text: String) {
            val encoded = java.util.Base64.getEncoder().encodeToString(text.encodeToByteArray())
            runBlocking { engine.writeOutput("\u001b]52;c;$encoded\u0007".toByteArray()) }
        }
        fun clipText() = compose.runOnUiThread {
            clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        }

        // Tile a (for example, Codex) is focused; user switches focus to tile b (for example,
        // Claude) just before tile a's in-flight OSC 52 copy reply arrives.
        runBlocking { assertTrue(f.owner.focus("b").await()) }
        frame()
        idle(200)
        emitOsc52(engineA, "from codex")
        compose.waitUntil(2_000) {
            frame()
            clipText() == "from codex"
        }

        // Once the new focused pane copies, the previous pane's grace ends immediately.
        emitOsc52(engineB, "from claude")
        compose.waitUntil(2_000) {
            frame()
            clipText() == "from claude"
        }
        emitOsc52(engineA, "stale after new copy")
        idle(200)
        assertEquals("from claude", clipText())

        // After the 1.5 s grace expires, delayed copies from the previous pane are ignored.
        runBlocking { assertTrue(f.owner.focus("a").await()) }
        frame()
        idle(1_700)
        emitOsc52(engineB, "too late")
        idle(200)
        assertEquals("from claude", clipText())

        // Switching a -> b -> a cancels a's grace before re-subscribing so a copy isn't duplicated.
        runBlocking { assertTrue(f.owner.focus("a").await()) }
        frame()
        runBlocking { assertTrue(f.owner.focus("b").await()) }
        frame()
        runBlocking { assertTrue(f.owner.focus("a").await()) }
        frame()
        emitOsc52(engineA, "back to a")
        compose.waitUntil(2_000) {
            frame()
            clipText() == "back to a"
        }

        // Clearing focus cancels grace immediately and starts no grace collector.
        runBlocking { assertTrue(f.owner.clearFocus().await()) }
        frame()
        emitOsc52(engineA, "after clear focus")
        idle(200)
        assertEquals("back to a", clipText())

        // Backgrounding the app cancels any active grace and starts no new grace (ADR 0008).
        runBlocking { assertTrue(f.owner.focus("a").await()) }
        frame()
        runBlocking { assertTrue(f.owner.focus("b").await()) }
        frame()
        compose.runOnUiThread { f.owner.backgrounded() }
        frame()
        emitOsc52(engineA, "bg from a")
        emitOsc52(engineB, "bg from b")
        idle(200)
        assertEquals("back to a", clipText())

        // Restore foreground, verify hiding the desktop also cancels grace immediately.
        compose.runOnUiThread { f.owner.foregroundEntry(deliberate = false) }
        compose.waitUntil(2_000) {
            frame()
            a.state.value is TerminalUiState.Live
        }
        runBlocking { assertTrue(f.owner.focus("a").await()) }
        frame()
        runBlocking { assertTrue(f.owner.focus("b").await()) }
        frame()
        compose.runOnUiThread { view.shown = false }
        frame()
        emitOsc52(engineA, "hidden desktop")
        idle(200)
        assertEquals("back to a", clipText())
    }

    private fun actionKeys(splitSecond: Boolean = false, block: ActionKeys.() -> Unit) {
        val desktop = ActionKeys(splitSecond)
        try {
            desktop.start()
            desktop.block()
        } finally {
            desktop.close()
        }
    }

    /** The focused session has two windows. Tile b's session has one. */
    private inner class ActionKeys(splitSecond: Boolean = false) {
        val keys =
            listOf(
                "next_window",
                "prev_window",
                "split_beside",
                "split_below",
                "zoom_pane",
                "new_window",
                "next_tile",
                "prev_tile",
                "fullscreen",
                "keyboard",
                "paste",
                "clear_focus",
            )
        val f =
            SavedWorkspaceFixture(
                desktopCollection(),
                preferences =
                    SavedPreferences(
                        keysWithoutKeyboard = false,
                        extraKeys = keys,
                        // A hardware keyboard's shortcut for each action: Ctrl+Alt with a letter,
                        // from A.
                        keyBindings =
                            BindingAction.entries.map {
                                SavedKeyBinding(
                                    android.view.KeyEvent.KEYCODE_A + it.ordinal,
                                    SHORTCUT_CTRL or SHORTCUT_ALT,
                                    it.id,
                                )
                            },
                    ),
                native = true,
                transformSnapshot = { screen ->
                    if (screen.sessionId != 42uL) screen
                    else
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
                                                if (splitSecond) {
                                                    val p = screen.windows.single().panes.single()
                                                    listOf(
                                                        p.copy(id = 109u, width = 39u),
                                                        p.copy(
                                                            id = 110u,
                                                            x = 40u,
                                                            width = 40u,
                                                        ),
                                                    )
                                                } else {
                                                    screen.windows.single().panes.map {
                                                        it.copy(id = 109u)
                                                    }
                                                },
                                        ),
                        )
                },
            )
        // The Add tile picker's creation, recorded and refused here (its tile is the picker's own
        // concern).
        val created = mutableListOf<String>()
        val targets =
            object : TmuxTargetService {
                override suspend fun newSession(host: SavedHost, name: String): CreatedWindow =
                    error("unused")

                override suspend fun newWindow(
                    host: SavedHost,
                    session: SessionSummary,
                    name: String,
                ): CreatedWindow {
                    created += "${session.id} '$name'"
                    error("refused here")
                }
            }
        lateinit var view: DesktopView
        lateinit var picker: TilePicker
        val a
            get() = f.owner.controller("a")!!

        val connection
            get() = f.raw.connections.first { it.snapshots.first().sessionId == 42uL }

        fun start() {
            assertTrue("a letter for each action", BindingAction.entries.size <= 26)
            compose.runOnUiThread {
                picker =
                    TilePicker(
                        RuntimeEnvironment.getApplication().resources,
                        f.owner,
                        targets,
                        CoroutineScope(SupervisorJob() + Dispatchers.Main),
                    )
                view = testDesktopView(activity.get(), f.owner, picker)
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
            ime(true)
        }

        fun close() = compose.runOnIdle {
            if (::view.isInitialized) view.release()
            activity.get().setContent {}
            f.close()
        }

        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }

        fun ime(visible: Boolean, height: Int = 120) {
            compose.runOnUiThread {
                activity
                    .get()
                    .window
                    .decorView
                    .dispatchApplyWindowInsets(
                        android.view.WindowInsets.Builder()
                            .setInsets(
                                android.view.WindowInsets.Type.ime(),
                                android.graphics.Insets.of(0, 0, 0, if (visible) height else 0),
                            )
                            .setVisible(android.view.WindowInsets.Type.ime(), visible)
                            .build(),
                    )
                val root = activity.get().window.decorView
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY),
                )
                root.layout(root.left, root.top, root.right, root.bottom)
            }
            frame()
            frame()
        }

        fun find(v: View, description: String): View? =
            if (v.contentDescription == description) v
            else
                (v as? ViewGroup)?.let { g ->
                    (0 until g.childCount).firstNotNullOfOrNull {
                        find(g.getChildAt(it), description)
                    }
                }

        fun key(description: String) = find(view.extraKeysRow, description)!!

        fun press(description: String) {
            compose.runOnUiThread { key(description).performClick() }
            frame()
        }

        fun saved() = f.owner.state.value.saved!!

        // Presses the action's shortcut, as a hardware keyboard does.
        fun shortcut(action: BindingAction) =
            view.shortcut(
                android.view.KeyEvent(
                    0,
                    0,
                    android.view.KeyEvent.ACTION_DOWN,
                    android.view.KeyEvent.KEYCODE_A + action.ordinal,
                    0,
                    android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_ALT_ON,
                ),
            )

        fun run(action: BindingAction) {
            compose.runOnUiThread { assertTrue("$action's shortcut", shortcut(action)) }
            frame()
        }

        fun hw(code: Int, meta: Int = 0, action: Int = android.view.KeyEvent.ACTION_DOWN) =
            compose.runOnUiThread {
                view.shortcut(android.view.KeyEvent(0, 0, action, code, 0, meta))
            }

        val ctrl = android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_CTRL_LEFT_ON
        val shift = android.view.KeyEvent.META_SHIFT_ON or android.view.KeyEvent.META_SHIFT_LEFT_ON
    }
}
