package com.tntmux.core.workspace

import android.view.KeyEvent
import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SHORTCUT_SHIFT
import com.tntmux.core.input.SavedKeyBinding
import com.tntmux.core.input.bound
import com.tntmux.core.input.moved
import com.tntmux.core.input.takenBy
import com.tntmux.core.input.unbound
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.testing.CollectionFixture
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A hardware keyboard's shortcuts for the bound actions: what may be one, how it reads, how it's
 * kept.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceKeyShortcutsTest {
    private val ctrl = SHORTCUT_CTRL
    private val ctrlShift = SHORTCUT_CTRL or SHORTCUT_SHIFT

    @Test
    fun anActionHasOneShortcutAndAShortcutOneAction() {
        val next = SavedKeyBinding(KeyEvent.KEYCODE_N, ctrlShift, "next_tile")
        val saved =
            SavedPreferences(
                keyBindings =
                    listOf(next, SavedKeyBinding(KeyEvent.KEYCODE_F5, 0, "a_newer_action")),
            )
        assertEquals(BindingAction.NEXT_TILE, saved.shortcutAction(KeyEvent.KEYCODE_N, ctrlShift))
        assertNull("exact modifiers", saved.shortcutAction(KeyEvent.KEYCODE_N, ctrl))
        assertNull("another build's action", saved.shortcutAction(KeyEvent.KEYCODE_F5, 0))
        assertNull(SavedPreferences().shortcutAction(KeyEvent.KEYCODE_N, ctrlShift))
        val bindings = listOf(next)
        // A new shortcut for the action replaces its old one; the old chord is free.
        val moved = bindings.bound(BindingAction.NEXT_TILE, KeyEvent.KEYCODE_RIGHT_BRACKET, ctrl)
        assertEquals(
            listOf(SavedKeyBinding(KeyEvent.KEYCODE_RIGHT_BRACKET, ctrl, "next_tile")),
            moved,
        )
        // The chord taken by another action leaves it.
        assertEquals(
            BindingAction.NEXT_TILE,
            bindings.takenBy(BindingAction.PREVIOUS_TILE, KeyEvent.KEYCODE_N, ctrlShift),
        )
        assertNull(
            "its own",
            bindings.takenBy(BindingAction.NEXT_TILE, KeyEvent.KEYCODE_N, ctrlShift),
        )
        assertNull(
            "free",
            bindings.takenBy(BindingAction.PREVIOUS_TILE, KeyEvent.KEYCODE_P, ctrlShift),
        )
        val taken = bindings.bound(BindingAction.PREVIOUS_TILE, KeyEvent.KEYCODE_N, ctrlShift)
        assertEquals(listOf(SavedKeyBinding(KeyEvent.KEYCODE_N, ctrlShift, "prev_tile")), taken)
        assertEquals(emptyList<SavedKeyBinding>(), taken.unbound(BindingAction.PREVIOUS_TILE))
        assertEquals(taken, taken.unbound(BindingAction.ZOOM_PANE))
    }

    @Test
    fun shortcutsSaveInOneAcknowledgedWriteAndAnInvalidSetSavesNothing() = runTest {
        val f = CollectionFixture(this)
        f.owner.foregroundEntry()
        runCurrent()
        val writes = f.preferences.writes
        val next = SavedKeyBinding(KeyEvent.KEYCODE_N, ctrlShift, "next_tile")
        assertTrue(
            f.owner.settings
                .update { it.copy(keyBindings = listOf(next)) }
                .also { runCurrent() }
                .await(),
        )
        assertEquals(listOf(next), f.preferences.saved.keyBindings)
        assertEquals(writes + 1, f.preferences.writes)
        assertFalse(
            f.owner.settings
                .update { it.copy(keyBindings = listOf(next, next.copy(action = "prev_tile"))) }
                .also { runCurrent() }
                .await(),
        )
        assertEquals(listOf(next), f.preferences.saved.keyBindings)
        f.finish()
    }
}
