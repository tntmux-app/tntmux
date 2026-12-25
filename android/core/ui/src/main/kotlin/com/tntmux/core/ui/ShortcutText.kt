package com.tntmux.core.ui

import android.content.res.Resources
import android.view.KeyEvent
import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.SHORTCUT_ALT
import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SHORTCUT_META
import com.tntmux.core.input.SHORTCUT_SHIFT
import com.tntmux.core.input.SavedKeyBinding

/** Formats the key bound to [action]. */
fun Resources.shortcutLabel(bindings: List<SavedKeyBinding>, action: BindingAction): String? =
    bindings.firstOrNull { it.action == action.id }?.let { shortcutLabel(it.key, it.modifiers) }

/** Formats the modifier chord and its final key, for example Ctrl+Shift+T. */
fun Resources.shortcutLabel(key: Int, modifiers: Int): String = buildList {
    if (modifiers and SHORTCUT_CTRL != 0) add(getString(R.string.modifier_cap_ctrl))
    if (modifiers and SHORTCUT_ALT != 0) add(getString(R.string.modifier_cap_alt))
    if (modifiers and SHORTCUT_SHIFT != 0) add(getString(R.string.modifier_cap_shift))
    if (modifiers and SHORTCUT_META != 0) add(getString(R.string.modifier_cap_meta))
    add(shortcutKeyName(key))
}
    .joinToString(getString(R.string.shortcut_separator))

private fun Resources.shortcutKeyName(key: Int): String =
    when (key) {
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> ('A' + (key - KeyEvent.KEYCODE_A)).toString()
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> ('0' + (key - KeyEvent.KEYCODE_0)).toString()
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> "F${key - KeyEvent.KEYCODE_F1 + 1}"
        KeyEvent.KEYCODE_DPAD_LEFT -> getString(R.string.key_name_left)
        KeyEvent.KEYCODE_DPAD_RIGHT -> getString(R.string.key_name_right)
        KeyEvent.KEYCODE_DPAD_UP -> getString(R.string.key_name_up)
        KeyEvent.KEYCODE_DPAD_DOWN -> getString(R.string.key_name_down)
        KeyEvent.KEYCODE_PAGE_UP -> getString(R.string.shortcut_page_up)
        KeyEvent.KEYCODE_PAGE_DOWN -> getString(R.string.shortcut_page_down)
        KeyEvent.KEYCODE_MOVE_HOME -> getString(R.string.key_name_home)
        KeyEvent.KEYCODE_MOVE_END -> getString(R.string.key_name_end)
        KeyEvent.KEYCODE_INSERT -> getString(R.string.key_name_ins)
        KeyEvent.KEYCODE_FORWARD_DEL -> getString(R.string.delete)
        KeyEvent.KEYCODE_DEL -> getString(R.string.key_name_bksp)
        KeyEvent.KEYCODE_TAB -> getString(R.string.key_name_tab)
        KeyEvent.KEYCODE_ENTER -> getString(R.string.key_name_enter)
        KeyEvent.KEYCODE_SPACE -> getString(R.string.shortcut_space)
        KeyEvent.KEYCODE_ESCAPE -> getString(R.string.key_name_esc)
        KeyEvent.KEYCODE_COMMA -> ","
        KeyEvent.KEYCODE_PERIOD -> "."
        KeyEvent.KEYCODE_MINUS -> "-"
        KeyEvent.KEYCODE_EQUALS -> "="
        KeyEvent.KEYCODE_LEFT_BRACKET -> "["
        KeyEvent.KEYCODE_RIGHT_BRACKET -> "]"
        KeyEvent.KEYCODE_BACKSLASH -> "\\"
        KeyEvent.KEYCODE_SEMICOLON -> ";"
        KeyEvent.KEYCODE_APOSTROPHE -> "'"
        KeyEvent.KEYCODE_SLASH -> "/"
        KeyEvent.KEYCODE_GRAVE -> "`"
        else -> getString(R.string.shortcut_key, key)
    }
