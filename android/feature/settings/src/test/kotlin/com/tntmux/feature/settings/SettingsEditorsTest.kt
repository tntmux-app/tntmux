package com.tntmux.feature.settings

import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performCustomAccessibilityActionWithLabel
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.test.withKeysDown
import com.tntmux.core.input.ExtraKeyCatalog
import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SHORTCUT_SHIFT
import com.tntmux.core.input.SavedKeyBinding
import com.tntmux.core.input.SavedMacro
import com.tntmux.core.testing.WorkspaceComposeHostTest
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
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
class SettingsEditorsTest : WorkspaceComposeHostTest() {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun extraKeysEditorOrdersChoosesAndSavesRowsWithOneAcknowledgedWrite() {
        // The editor, as the desktop's popups show it from Settings or the row's Edit key.
        val f = workspaceFixture(desktopCollection().copy(autoResume = false))
        val preview = hasAnyAncestor(hasContentDescription("Extra keys preview"))
        val editing = mutableStateOf(true)
        fun chip(description: String) =
            compose.onNode(hasContentDescription(description) and !preview)
        fun rowKey(name: String, position: Int, size: Int) =
            compose.onNodeWithContentDescription("Row key Terminal key $name, $position of $size")
        try {
            onMain { f.owner.foregroundEntry(deliberate = false) }
            content {
                MaterialTheme {
                    val saved =
                        f.owner.settings.state.collectAsState().value.run {
                            preferences.takeIf { loaded }
                        }
                    if (saved != null) {
                        if (editing.value)
                            ExtraKeysEditor(f.owner.settings, saved) { editing.value = false }
                        else
                            WorkspaceSettingsScreen(
                                f.owner.settings,
                                { editing.value = true },
                                {},
                                {},
                                {},
                                {},
                            )
                    }
                }
            }
            // Its preview is laid out like the row but inert.
            compose
                .onNode(hasContentDescription("Terminal key Esc") and preview)
                .assertIsNotEnabled()
            compose.onNodeWithText("Save").assertIsNotEnabled()
            compose.onNodeWithText("Reset to defaults").assertIsNotEnabled()
            compose.onNodeWithText("1 row").performClick()
            compose.onNodeWithText("Reset to defaults").assertIsEnabled()
            compose.onNodeWithText("Save").assertIsEnabled()
            // Select, then move or remove; TalkBack has the same actions, only where they can
            // apply.
            fun actions(node: SemanticsNodeInteraction) =
                node
                    .fetchSemanticsNode()
                    .config[androidx.compose.ui.semantics.SemanticsActions.CustomActions]
                    .map { it.label }
            assertEquals(listOf("Move right", "Remove"), actions(rowKey("Esc", 1, 14)))
            assertEquals(listOf("Move left", "Remove"), actions(rowKey("Page down", 14, 14)))
            assertEquals(
                listOf("Move left", "Move right", "Remove"),
                actions(rowKey("Home", 4, 14)),
            )
            rowKey("Esc", 1, 14).performClick()
            compose.onNodeWithText("Move left").assertIsNotEnabled()
            compose.onNodeWithText("Move right").performClick()
            rowKey("Esc", 2, 14).assertIsSelected().performClick()
            compose.onNodeWithText("Move left").assertDoesNotExist()
            rowKey("Page down", 14, 14).performScrollTo().performClick()
            compose.onNodeWithText("Move right").assertIsNotEnabled()
            compose.onNodeWithText("Remove").performClick()
            compose
                .onNode(hasContentDescription("Row key Terminal key Page down", substring = true))
                .assertDoesNotExist()
            rowKey("Home", 4, 13).performCustomAccessibilityActionWithLabel("Move left")
            rowKey("Home", 3, 13).performCustomAccessibilityActionWithLabel("Move right")
            rowKey("Minus", 3, 13).performCustomAccessibilityActionWithLabel("Remove")
            // Grouped keys toggle membership; new keys go last.
            chip("Terminal key F5").performScrollTo().performClick()
            chip("Terminal key Tab").performScrollTo().assertIsSelected().performClick()
            rowKey("F5", 12, 12).assertExists()
            // A failed save keeps the draft; nothing is half-written.
            compose.runOnIdle {
                f.preferencesRepo.gateOnWrite = f.preferencesRepo.writes + 1
                f.preferencesRepo.writeGate = CompletableDeferred()
                f.preferencesRepo.writeFailure = java.io.IOException("Keys disk full")
            }
            compose.onNodeWithText("Save").performClick()
            compose.onNodeWithText("Saving…").assertIsNotEnabled()
            compose.onNodeWithText("Cancel").assertIsNotEnabled()
            compose.runOnIdle { f.preferencesRepo.writeGate!!.complete(Unit) }
            compose
                .onNodeWithText("Extra keys could not be saved. Retry.")
                .performScrollTo()
                .assertIsDisplayed()
            compose.runOnIdle {
                assertNull(f.preferencesRepo.saved.extraKeys)
                f.preferencesRepo.writeFailure = null
            }
            rowKey("F5", 12, 12).assertExists()
            val writes = f.preferencesRepo.writes
            compose.onNodeWithText("Save").performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.preferencesRepo.saved.extraKeys != null
            }
            compose.onNodeWithText("Save").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(
                    listOf(
                        "slash",
                        "esc",
                        "home",
                        "up",
                        "end",
                        "pgup",
                        "ctrl",
                        "alt",
                        "left",
                        "down",
                        "right",
                        "f5",
                    ),
                    f.preferencesRepo.saved.extraKeys,
                )
                assertEquals(1, f.preferencesRepo.saved.extraKeyRows)
                assertEquals(writes + 1, f.preferencesRepo.writes)
            }
            // Settings opens the same editor; Cancel writes nothing and Reset restores the
            // defaults.
            compose
                .onNodeWithText("12 keys in 1 row above the keyboard")
                .performScrollTo()
                .assertIsDisplayed()
            compose.onNodeWithText("Extra keys").performScrollTo().performClick()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Reset to defaults").assertDoesNotExist()
            compose.runOnIdle { assertEquals(writes + 1, f.preferencesRepo.writes) }
            compose.onNodeWithText("Extra keys").performScrollTo().performClick()
            compose.onNodeWithText("Reset to defaults").performScrollTo().performClick()
            rowKey("Page down", 14, 14).assertExists()
            compose.onNodeWithText("Save").performClick()
            compose
                .onNodeWithText("14 keys in 2 rows above the keyboard")
                .performScrollTo()
                .assertIsDisplayed()
            compose.runOnIdle {
                assertNull(f.preferencesRepo.saved.extraKeys)
                assertEquals(2, f.preferencesRepo.saved.extraKeyRows)
            }
        } finally {
            compose.runOnIdle {
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun theExtraKeysEditorWritesMacroKeysThatTypeTheirText() {
        // Macros in the editor, as the desktop's popups show it. Its text fields keep Robolectric's
        // Compose from idling
        // over the desktop, so the test shows the editor in plain content.
        val f = workspaceFixture(desktopCollection().copy(autoResume = false))
        val editing = mutableStateOf(true)
        fun rowKey(description: String) =
            compose.onNodeWithContentDescription("Row key $description")
        try {
            onMain { f.owner.foregroundEntry(deliberate = false) }
            content {
                MaterialTheme {
                    val saved =
                        f.owner.settings.state.collectAsState().value.run {
                            preferences.takeIf { loaded }
                        }
                    if (saved != null && editing.value)
                        ExtraKeysEditor(f.owner.settings, saved) { editing.value = false }
                }
            }
            // New macro… asks for a label and the text the key types; Add key waits for both.
            compose.onNodeWithText("New macro…").performScrollTo().performClick()
            compose.onNodeWithText("Add key").assertIsNotEnabled()
            compose.onNodeWithText("A key needs a label.").assertExists()
            compose.onNodeWithContentDescription("Macro label").performTextInput("gs")
            compose.onNodeWithText("Shown on the key.").assertExists()
            compose.onNodeWithText("Add key").assertIsNotEnabled()
            compose.onNodeWithText("Enter the text the key types.").assertExists()
            compose.onNodeWithContentDescription("Macro text").performTextInput("git status\n")
            compose.onNodeWithText("A line break is Enter.").assertExists()
            compose.onNodeWithText("Add key").performScrollTo().performClick()
            rowKey("Macro gs, 15 of 15").assertExists()
            compose.onNodeWithText("Save").assertIsEnabled()
            // A macro being written holds Save until it's added or discarded.
            compose.onNodeWithText("New macro…").performScrollTo().performClick()
            compose.onNodeWithText("Save").assertIsNotEnabled()
            compose.onNodeWithContentDescription("Macro label").performTextInput("x")
            compose.onNodeWithText("Discard macro").performScrollTo().performClick()
            compose.onNodeWithText("Save").assertIsEnabled()
            compose
                .onNode(hasContentDescription("Row key Macro x", substring = true))
                .assertDoesNotExist()
            // A selected macro's key is edited in place.
            rowKey("Macro gs, 15 of 15").performScrollTo().performClick()
            compose.onNodeWithText("Edit macro").performScrollTo().performClick()
            compose.onNodeWithText("Update key").assertIsEnabled()
            compose.onNodeWithContentDescription("Macro label").performTextReplacement("st")
            compose.onNodeWithText("Update key").performScrollTo().performClick()
            rowKey("Macro st, 15 of 15").assertExists().performScrollTo().performClick()
            compose.onNodeWithText("Edit macro").assertExists()
            // Selecting another key leaves the macro's Edit.
            rowKey("Terminal key Esc, 1 of 15").performScrollTo().performClick()
            compose.onNodeWithText("Edit macro").assertDoesNotExist()
            // One save keeps the row and its macro.
            compose.onNodeWithText("Save").performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.preferencesRepo.saved.extraKeyMacros.isNotEmpty()
            }
            compose.runOnIdle {
                assertEquals(
                    ExtraKeyCatalog.resolve(null, emptyList()).map { it.id } + "macro_1",
                    f.preferencesRepo.saved.extraKeys,
                )
                assertEquals(
                    listOf(SavedMacro("macro_1", "st", "git status\n")),
                    f.preferencesRepo.saved.extraKeyMacros,
                )
                editing.value = true
            }
            // Removing its key deletes it.
            rowKey("Macro st, 15 of 15").performScrollTo().performClick()
            compose.onNodeWithText("Remove").performScrollTo().performClick()
            compose.onNodeWithText("Save").performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.preferencesRepo.saved.extraKeyMacros.isEmpty()
            }
            compose.runOnIdle { assertNull(f.preferencesRepo.saved.extraKeys) }
        } finally {
            compose.runOnIdle {
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun theKeyShortcutsEditorSetsAnActionsShortcutByPressingItAndSavesOnce() {
        // A hardware keyboard's shortcuts for the bound actions, none by default.
        val f = workspaceFixture(desktopCollection().copy(autoResume = false))
        val editing = mutableStateOf(true)
        val ctrlShift = SHORTCUT_CTRL or SHORTCUT_SHIFT
        val recorder = compose.onNodeWithContentDescription("Waiting for a shortcut")
        fun set(action: String) =
            compose
                .onNodeWithContentDescription("Set shortcut: $action")
                .performScrollTo()
                .performClick()
        fun clear(action: String) =
            compose.onNodeWithContentDescription("Clear shortcut: $action").performScrollTo()
        try {
            onMain { f.owner.foregroundEntry(deliberate = false) }
            content {
                MaterialTheme {
                    val saved =
                        f.owner.settings.state.collectAsState().value.run {
                            preferences.takeIf { loaded }
                        }
                    if (saved != null) {
                        if (editing.value)
                            KeyShortcutsEditor(f.owner.settings, saved) { editing.value = false }
                        else
                            WorkspaceSettingsScreen(
                                f.owner.settings,
                                {},
                                { editing.value = true },
                                {},
                                {},
                                {},
                            )
                    }
                }
            }
            compose.onNodeWithText("Save").assertIsNotEnabled()
            clear("Next tile").assertIsNotEnabled()
            // Set waits, focused, for a press: a modifier alone waits on, a plain key types,
            // Ctrl+Shift+N is a shortcut.
            set("Next tile")
            recorder.assertIsFocused()
            recorder.performKeyInput {
                keyDown(Key.CtrlLeft)
                keyUp(Key.CtrlLeft)
            }
            recorder.assertExists()
            // Volume and the other system keys keep their meaning: no note, still waiting.
            recorder.performKeyInput { pressKey(Key.VolumeUp) }
            recorder.assertExists()
            compose.onNodeWithText("types", substring = true).assertDoesNotExist()
            recorder.performKeyInput { pressKey(Key.T) }
            compose
                .onNodeWithText("T types. Use Ctrl, Alt or Meta with a key, or a function key.")
                .assertExists()
            recorder.performKeyInput {
                withKeysDown(listOf(Key.CtrlLeft, Key.ShiftLeft)) { pressKey(Key.N) }
            }
            recorder.assertDoesNotExist()
            compose.onNodeWithText("Ctrl+Shift+N").assertExists()
            clear("Next tile").assertIsEnabled()
            compose.onNodeWithText("Save").assertIsEnabled()
            // Another action's shortcut moves to this one, and the note says from where.
            set("Previous tile")
            recorder.performKeyInput {
                withKeysDown(listOf(Key.CtrlLeft, Key.ShiftLeft)) { pressKey(Key.N) }
            }
            compose.onNodeWithText("Ctrl+Shift+N was Next tile.").assertExists()
            clear("Next tile").assertIsNotEnabled()
            // Esc alone stops waiting; a function key needs no modifier; Clear takes one away.
            set("Fullscreen, or restore")
            recorder.performKeyInput { pressKey(Key.Escape) }
            recorder.assertDoesNotExist()
            set("Fullscreen, or restore")
            recorder.performKeyInput { pressKey(Key.F2) }
            compose.onNodeWithText("F2").assertExists()
            set("Zoom the pane, or unzoom it")
            recorder.performKeyInput { withKeyDown(Key.AltLeft) { pressKey(Key.Z) } }
            clear("Zoom the pane, or unzoom it").assertIsEnabled().performClick()
            compose.onNodeWithText("Alt+Z").assertDoesNotExist()
            // A failed save keeps the draft; nothing is half-written.
            compose.runOnIdle {
                f.preferencesRepo.gateOnWrite = f.preferencesRepo.writes + 1
                f.preferencesRepo.writeGate = CompletableDeferred()
                f.preferencesRepo.writeFailure = java.io.IOException("Shortcuts disk full")
            }
            compose.onNodeWithText("Save").performClick()
            compose.onNodeWithText("Saving…").assertIsNotEnabled()
            compose.onNodeWithText("Cancel").assertIsNotEnabled()
            compose.runOnIdle { f.preferencesRepo.writeGate!!.complete(Unit) }
            compose
                .onNodeWithText("Shortcuts could not be saved. Retry.")
                .performScrollTo()
                .assertIsDisplayed()
            compose.runOnIdle {
                assertTrue(f.preferencesRepo.saved.keyBindings.isEmpty())
                f.preferencesRepo.writeFailure = null
            }
            val writes = f.preferencesRepo.writes
            compose.onNodeWithText("Save").performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.preferencesRepo.saved.keyBindings.isNotEmpty()
            }
            compose.onNodeWithText("Save").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(
                    listOf(
                        SavedKeyBinding(android.view.KeyEvent.KEYCODE_N, ctrlShift, "prev_tile"),
                        SavedKeyBinding(android.view.KeyEvent.KEYCODE_F2, 0, "fullscreen"),
                    ),
                    f.preferencesRepo.saved.keyBindings,
                )
                assertEquals(writes + 1, f.preferencesRepo.writes)
            }
            // Settings counts them and opens the editor on them; Cancel writes nothing.
            compose.onNodeWithText("2 shortcuts").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Keyboard shortcuts").performScrollTo().performClick()
            compose.onNodeWithText("Ctrl+Shift+N").assertExists()
            clear("Previous tile").performClick()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("2 shortcuts").performScrollTo().assertIsDisplayed()
            compose.runOnIdle { assertEquals(writes + 1, f.preferencesRepo.writes) }
        } finally {
            compose.runOnIdle {
                activity.get().setContent {}
                f.close()
            }
        }
    }
}
