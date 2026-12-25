package com.tntmux.core.ui

import android.view.KeyEvent
import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.ExtraKeyCatalog
import com.tntmux.core.input.MacroKey
import com.tntmux.core.input.SHORTCUT_ALT
import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SHORTCUT_META
import com.tntmux.core.input.SHORTCUT_SHIFT
import com.tntmux.core.input.SavedKeyBinding
import com.tntmux.core.input.SavedMacro
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en")
class UiResourcesTest {
    private val resources
        get() = RuntimeEnvironment.getApplication().resources

    @Test
    fun sessionCountsUseTheLocaleAndKeepUnsignedValues() {
        assertEquals("1 window", resources.windowsText(1u))
        assertEquals("0 windows", resources.windowsText(0u))
        assertEquals("Detached", resources.attachedText(0u))
        assertEquals("1 client attached", resources.attachedText(1u))
        assertEquals("4294967295 clients attached", resources.attachedText(UInt.MAX_VALUE))
    }

    @Test
    fun everyKeyHasItsCapAndSpokenDescription() {
        val expectedDescriptions =
            mapOf(
                "ctrl" to "Control modifier",
                "alt" to "Alt modifier",
                "shift" to "Shift modifier",
                "esc" to "Terminal key Esc",
                "tab" to "Terminal key Tab",
                "enter" to "Terminal key Enter",
                "bksp" to "Terminal key Backspace",
                "ins" to "Terminal key Insert",
                "del" to "Terminal key Delete",
                "up" to "Terminal key Up",
                "down" to "Terminal key Down",
                "left" to "Terminal key Left",
                "right" to "Terminal key Right",
                "home" to "Terminal key Home",
                "end" to "Terminal key End",
                "pgup" to "Terminal key Page up",
                "pgdn" to "Terminal key Page down",
                "minus" to "Terminal key Minus",
                "slash" to "Terminal key Slash",
                "pipe" to "Terminal key Pipe",
                "backslash" to "Terminal key Backslash",
                "tilde" to "Terminal key Tilde",
                "backtick" to "Terminal key Backtick",
                "underscore" to "Terminal key Underscore",
                "colon" to "Terminal key Colon",
                "semicolon" to "Terminal key Semicolon",
                "quote" to "Terminal key Quote",
                "dquote" to "Terminal key Double quote",
                "lt" to "Terminal key Less than",
                "gt" to "Terminal key Greater than",
                "lbrace" to "Terminal key Left brace",
                "rbrace" to "Terminal key Right brace",
                "lbracket" to "Terminal key Left bracket",
                "rbracket" to "Terminal key Right bracket",
                "lparen" to "Terminal key Left parenthesis",
                "rparen" to "Terminal key Right parenthesis",
                "equals" to "Terminal key Equals",
                "plus" to "Terminal key Plus",
                "asterisk" to "Terminal key Asterisk",
                "ampersand" to "Terminal key Ampersand",
                "caret" to "Terminal key Caret",
                "percent" to "Terminal key Percent",
                "dollar" to "Terminal key Dollar",
                "hash" to "Terminal key Hash",
                "at" to "Terminal key At",
                "bang" to "Terminal key Exclamation",
                "question" to "Terminal key Question",
                "comma" to "Terminal key Comma",
                "period" to "Terminal key Period",
                "next_window" to "Next tmux window",
                "prev_window" to "Previous tmux window",
                "split_beside" to "Split the pane side by side",
                "split_below" to "Split the pane above and below",
                "zoom_pane" to "Zoom the pane, or unzoom it",
                "new_window" to "New tmux window in a new tile",
                "next_tile" to "Next tile",
                "prev_tile" to "Previous tile",
                "fullscreen" to "Fullscreen, or restore",
                "keyboard" to "Show or hide the keyboard",
                "palette" to "Command palette",
                "paste" to "Paste clipboard",
                "clear_focus" to "Clear tile focus",
                "macro_1" to "Macro Say ✓",
            ) + (1..12).associate { "f$it" to "Terminal key F$it" }
        val keys = ExtraKeyCatalog.all + MacroKey(SavedMacro("macro_1", "Say ✓", "Hi"))
        assertEquals(expectedDescriptions, keys.associate { it.id to resources.keyDescription(it) })
        for (key in keys) assertEquals(key.label, resources.keyLabel(key))
    }

    @Test
    fun colorsHaveNamesOrShowTheirHexValue() {
        assertEquals("None", resources.barColorName(""))
        assertEquals("Teal", resources.barColorName("#1e9e8a"))
        assertEquals("#123456", resources.barColorName("123456"))
        assertEquals("Not a color", resources.barColorName("#12345"))
    }

    @Test
    fun shortcutsReadAsTheirModifiersThenTheirKey() {
        val allModifiers = (SHORTCUT_CTRL or SHORTCUT_SHIFT) or SHORTCUT_ALT or SHORTCUT_META
        assertEquals(
            "Ctrl+Alt+Shift+Meta+A",
            resources.shortcutLabel(KeyEvent.KEYCODE_A, allModifiers),
        )
        assertEquals("Ctrl+Z", resources.shortcutLabel(KeyEvent.KEYCODE_Z, SHORTCUT_CTRL))
        assertEquals("Alt+0", resources.shortcutLabel(KeyEvent.KEYCODE_0, SHORTCUT_ALT))
        assertEquals("Meta+9", resources.shortcutLabel(KeyEvent.KEYCODE_9, SHORTCUT_META))
        assertEquals("F1", resources.shortcutLabel(KeyEvent.KEYCODE_F1, 0))
        assertEquals("Shift+F12", resources.shortcutLabel(KeyEvent.KEYCODE_F12, SHORTCUT_SHIFT))
        assertEquals(
            "Ctrl+Shift+Page Up",
            resources.shortcutLabel(KeyEvent.KEYCODE_PAGE_UP, (SHORTCUT_CTRL or SHORTCUT_SHIFT)),
        )
        assertEquals(
            "Ctrl+Left",
            resources.shortcutLabel(KeyEvent.KEYCODE_DPAD_LEFT, SHORTCUT_CTRL),
        )
        assertEquals("Ctrl+`", resources.shortcutLabel(KeyEvent.KEYCODE_GRAVE, SHORTCUT_CTRL))
        assertEquals(
            "Ctrl+Key 300",
            resources.shortcutLabel(KeyEvent.KEYCODE_FEATURED_APP_4, SHORTCUT_CTRL),
        )
        assertEquals("Ctrl+Key 6", resources.shortcutLabel(KeyEvent.KEYCODE_0 - 1, SHORTCUT_CTRL))
        assertEquals("Ctrl+Key 28", resources.shortcutLabel(KeyEvent.KEYCODE_A - 1, SHORTCUT_CTRL))
        val binding =
            SavedKeyBinding(
                KeyEvent.KEYCODE_RIGHT_BRACKET,
                SHORTCUT_CTRL,
                BindingAction.NEXT_TILE.id,
            )
        assertEquals("Ctrl+]", resources.shortcutLabel(listOf(binding), BindingAction.NEXT_TILE))
        assertEquals(null, resources.shortcutLabel(listOf(binding), BindingAction.PREVIOUS_TILE))
    }

    @Test
    fun shortcutsNameNavigationAndEditingKeysAndShowLiteralPunctuation() {
        val names =
            mapOf(
                KeyEvent.KEYCODE_DPAD_LEFT to "Left",
                KeyEvent.KEYCODE_DPAD_RIGHT to "Right",
                KeyEvent.KEYCODE_DPAD_UP to "Up",
                KeyEvent.KEYCODE_DPAD_DOWN to "Down",
                KeyEvent.KEYCODE_PAGE_UP to "Page Up",
                KeyEvent.KEYCODE_PAGE_DOWN to "Page Down",
                KeyEvent.KEYCODE_MOVE_HOME to "Home",
                KeyEvent.KEYCODE_MOVE_END to "End",
                KeyEvent.KEYCODE_INSERT to "Insert",
                KeyEvent.KEYCODE_FORWARD_DEL to "Delete",
                KeyEvent.KEYCODE_DEL to "Backspace",
                KeyEvent.KEYCODE_TAB to "Tab",
                KeyEvent.KEYCODE_ENTER to "Enter",
                KeyEvent.KEYCODE_SPACE to "Space",
                KeyEvent.KEYCODE_ESCAPE to "Esc",
                KeyEvent.KEYCODE_COMMA to ",",
                KeyEvent.KEYCODE_PERIOD to ".",
                KeyEvent.KEYCODE_MINUS to "-",
                KeyEvent.KEYCODE_EQUALS to "=",
                KeyEvent.KEYCODE_LEFT_BRACKET to "[",
                KeyEvent.KEYCODE_RIGHT_BRACKET to "]",
                KeyEvent.KEYCODE_BACKSLASH to "\\",
                KeyEvent.KEYCODE_SEMICOLON to ";",
                KeyEvent.KEYCODE_APOSTROPHE to "'",
                KeyEvent.KEYCODE_SLASH to "/",
                KeyEvent.KEYCODE_GRAVE to "`",
            )
        for ((key, name) in names) {
            assertEquals(name, resources.shortcutLabel(key, 0))
        }
    }
}
