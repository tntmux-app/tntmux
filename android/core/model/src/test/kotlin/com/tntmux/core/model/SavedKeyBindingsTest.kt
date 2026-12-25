package com.tntmux.core.model

import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SHORTCUT_SHIFT
import com.tntmux.core.input.SavedKeyBinding
import com.tntmux.core.input.readableKeyBindings
import com.tntmux.core.input.validKeyBindings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

// Android key codes as stored in shortcut records.
private const val KEYCODE_A = 29
private const val KEYCODE_M = 41
private const val KEYCODE_N = 42
private const val KEYCODE_T = 48
private const val KEYCODE_F2 = 132

class SavedKeyBindingsTest {
    private val ctrl = SHORTCUT_CTRL
    private val ctrlShift = SHORTCUT_CTRL or SHORTCUT_SHIFT

    @Test
    fun writesAreStrictAndReadsSkipAnotherBuildsShortcuts() {
        val next = SavedKeyBinding(KEYCODE_N, ctrlShift, "next_tile")
        val saved =
            SavedPreferences(
                keyBindings = listOf(next, SavedKeyBinding(KEYCODE_F2, 0, "fullscreen")),
            )
        assertEquals(saved, PreferencesCodec.decode(PreferencesCodec.encode(saved)))
        assertTrue("none by default", SavedPreferences().keyBindings.isEmpty())
        val encoded = PreferencesCodec.encode(SavedPreferences()).decodeToString()
        assertTrue(encoded.contains("\"keyBindings\":[]"))
        assertEquals(
            SavedPreferences(),
            PreferencesCodec.decode(encoded.replace(",\"keyBindings\":[]", "").encodeToByteArray()),
        )
        for (invalid in
            listOf(
                listOf(next, next.copy(action = "prev_tile")),
                listOf(next, next.copy(key = KEYCODE_M)),
                listOf(next.copy(action = "a_newer_action")),
                listOf(next.copy(modifiers = 0)),
            )) {
            assertFalse(validKeyBindings(invalid))
            assertThrows(IllegalArgumentException::class.java) {
                PreferencesCodec.encode(SavedPreferences(keyBindings = invalid))
            }
        }
        // Another build's actions and keys are skipped; a chord's or an action's first binding
        // wins.
        val newer =
            encoded.replace(
                "\"keyBindings\":[]",
                "\"keyBindings\":[" +
                    "{\"key\":$KEYCODE_N,\"modifiers\":5,\"action\":\"next_tile\"}," +
                    "{\"key\":$KEYCODE_N,\"modifiers\":5,\"action\":\"prev_tile\"}," +
                    "{\"key\":$KEYCODE_T,\"modifiers\":1,\"action\":\"a_newer_action\"}," +
                    "{\"key\":$KEYCODE_T,\"modifiers\":0,\"action\":\"zoom_pane\"}," +
                    "{\"key\":$KEYCODE_M,\"modifiers\":5,\"action\":\"next_tile\"}]",
            )
        assertEquals(listOf(next), PreferencesCodec.decode(newer.encodeToByteArray()).keyBindings)
        val actions = BindingAction.entries.map { it.id }
        val many =
            List(30) { index ->
                SavedKeyBinding(
                    KEYCODE_A + index % 26,
                    1 + index / 26,
                    actions[index % actions.size],
                )
            }
        assertEquals(many.take(actions.size), readableKeyBindings(many))
    }
}
