package com.tntmux.core.ui

import android.view.KeyEvent
import com.tntmux.core.input.SHORTCUT_ALT
import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SHORTCUT_META
import com.tntmux.core.input.SHORTCUT_SHIFT
import com.tntmux.core.input.isModifierKey
import com.tntmux.core.input.isShortcut
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A hardware keyboard's shortcuts for the bound actions: what may be one, how it reads, how it's
 * kept.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ShortcutModifiersTest {
    private val ctrl = SHORTCUT_CTRL
    private val ctrlShift = SHORTCUT_CTRL or SHORTCUT_SHIFT

    @Test
    fun modifiersComeFromTheMetaStateAndAShortcutNeedsCtrlAltOrMetaOrAFunctionKey() {
        assertEquals(0, shortcutModifiers(0))
        assertEquals(
            SHORTCUT_CTRL,
            shortcutModifiers(KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON),
        )
        assertEquals(SHORTCUT_ALT, shortcutModifiers(KeyEvent.META_ALT_ON))
        assertEquals(
            SHORTCUT_ALT,
            shortcutModifiers(KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON),
        )
        assertEquals(
            "AltGr types",
            0,
            shortcutModifiers(KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON),
        )
        assertEquals(
            SHORTCUT_ALT,
            shortcutModifiers(
                KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON or KeyEvent.META_ALT_RIGHT_ON,
            ),
        )
        assertEquals(
            SHORTCUT_SHIFT,
            shortcutModifiers(KeyEvent.META_SHIFT_ON or KeyEvent.META_CAPS_LOCK_ON),
        )
        assertEquals(SHORTCUT_META, shortcutModifiers(KeyEvent.META_META_ON))
        assertEquals(
            15,
            shortcutModifiers(
                KeyEvent.META_CTRL_ON or
                    KeyEvent.META_ALT_ON or
                    KeyEvent.META_SHIFT_ON or
                    KeyEvent.META_META_ON,
            ),
        )
        assertTrue(isShortcut(KeyEvent.KEYCODE_T, ctrl))
        assertTrue(isShortcut(KeyEvent.KEYCODE_T, SHORTCUT_ALT))
        assertTrue(isShortcut(KeyEvent.KEYCODE_T, SHORTCUT_META or SHORTCUT_SHIFT))
        assertTrue(isShortcut(KeyEvent.KEYCODE_F1, 0))
        assertTrue(isShortcut(KeyEvent.KEYCODE_F12, SHORTCUT_SHIFT))
        assertFalse("typing", isShortcut(KeyEvent.KEYCODE_T, 0))
        assertFalse("a capital", isShortcut(KeyEvent.KEYCODE_T, SHORTCUT_SHIFT))
        assertFalse("F13 is no function key here", isShortcut(KeyEvent.KEYCODE_F12 + 1, 0))
        assertFalse(isShortcut(KeyEvent.KEYCODE_ESCAPE, 0))
        assertFalse("a modifier alone", isShortcut(KeyEvent.KEYCODE_CTRL_LEFT, ctrl))
        assertTrue(isModifierKey(KeyEvent.KEYCODE_SHIFT_RIGHT))
        assertFalse(isModifierKey(KeyEvent.KEYCODE_T))
        assertFalse(isShortcut(KeyEvent.KEYCODE_UNKNOWN, ctrl))
        assertFalse(isShortcut(1000, ctrl))
        assertFalse(isShortcut(KeyEvent.KEYCODE_T, 16))
        assertFalse(isShortcut(KeyEvent.KEYCODE_T, -1))
    }
}
