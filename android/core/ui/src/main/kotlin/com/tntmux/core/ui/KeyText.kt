package com.tntmux.core.ui

import android.content.res.Resources
import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.ExtraKeyItem
import com.tntmux.core.input.MacroKey
import com.tntmux.core.input.TerminalModifier

/** The key cap. Symbols, function key numbers, and user-defined macro labels are literal. */
fun Resources.keyLabel(item: ExtraKeyItem): String =
    when (item) {
        ExtraKey.ESCAPE -> getString(R.string.key_name_esc)
        ExtraKey.TAB -> getString(R.string.key_name_tab)
        ExtraKey.ENTER -> getString(R.string.key_name_enter)
        ExtraKey.BACKSPACE -> getString(R.string.key_cap_bksp)
        ExtraKey.INSERT -> getString(R.string.key_cap_ins)
        ExtraKey.DELETE -> getString(R.string.key_cap_del)
        ExtraKey.HOME -> getString(R.string.key_name_home)
        ExtraKey.END -> getString(R.string.key_name_end)
        ExtraKey.PAGE_UP -> getString(R.string.key_cap_pgup)
        ExtraKey.PAGE_DOWN -> getString(R.string.key_cap_pgdn)
        BindingAction.NEXT_WINDOW -> getString(R.string.action_cap_next_window)
        BindingAction.PREVIOUS_WINDOW -> getString(R.string.action_cap_prev_window)
        BindingAction.SPLIT_BESIDE -> getString(R.string.action_cap_split_beside)
        BindingAction.SPLIT_BELOW -> getString(R.string.action_cap_split_below)
        BindingAction.ZOOM_PANE -> getString(R.string.action_cap_zoom_pane)
        BindingAction.NEW_WINDOW -> getString(R.string.action_cap_new_window)
        BindingAction.NEXT_TILE -> getString(R.string.action_cap_next_tile)
        BindingAction.PREVIOUS_TILE -> getString(R.string.action_cap_prev_tile)
        BindingAction.FULLSCREEN -> getString(R.string.action_cap_fullscreen)
        BindingAction.PALETTE -> getString(R.string.action_cap_palette)
        BindingAction.PASTE -> getString(R.string.action_cap_paste)
        BindingAction.CLEAR_FOCUS -> getString(R.string.action_cap_clear_focus)
        TerminalModifier.CTRL -> getString(R.string.modifier_cap_ctrl)
        TerminalModifier.ALT -> getString(R.string.modifier_cap_alt)
        TerminalModifier.SHIFT -> getString(R.string.modifier_cap_shift)
        else -> item.label
    }

/** The spoken name of a key or bound action. */
fun Resources.keyDescription(item: ExtraKeyItem): String =
    when (item) {
        is BindingAction ->
            getString(
                when (item) {
                    BindingAction.NEXT_WINDOW -> R.string.action_next_window
                    BindingAction.PREVIOUS_WINDOW -> R.string.action_prev_window
                    BindingAction.SPLIT_BESIDE -> R.string.action_split_beside
                    BindingAction.SPLIT_BELOW -> R.string.action_split_below
                    BindingAction.ZOOM_PANE -> R.string.action_zoom_pane
                    BindingAction.NEW_WINDOW -> R.string.action_new_window
                    BindingAction.NEXT_TILE -> R.string.action_next_tile
                    BindingAction.PREVIOUS_TILE -> R.string.action_prev_tile
                    BindingAction.FULLSCREEN -> R.string.action_fullscreen
                    BindingAction.KEYBOARD -> R.string.action_keyboard
                    BindingAction.PALETTE -> R.string.action_palette
                    BindingAction.PASTE -> R.string.action_paste
                    BindingAction.CLEAR_FOCUS -> R.string.action_clear_focus
                },
            )
        is TerminalModifier ->
            getString(
                when (item) {
                    TerminalModifier.CTRL -> R.string.modifier_ctrl
                    TerminalModifier.ALT -> R.string.modifier_alt
                    TerminalModifier.SHIFT -> R.string.modifier_shift
                },
            )
        is MacroKey -> getString(R.string.macro_description, item.macro.label)
        is ExtraKey ->
            getString(
                R.string.key_description,
                when (item) {
                    ExtraKey.ESCAPE -> getString(R.string.key_name_esc)
                    ExtraKey.TAB -> getString(R.string.key_name_tab)
                    ExtraKey.ENTER -> getString(R.string.key_name_enter)
                    ExtraKey.BACKSPACE -> getString(R.string.key_name_bksp)
                    ExtraKey.INSERT -> getString(R.string.key_name_ins)
                    ExtraKey.DELETE -> getString(R.string.delete)
                    ExtraKey.UP -> getString(R.string.key_name_up)
                    ExtraKey.DOWN -> getString(R.string.key_name_down)
                    ExtraKey.LEFT -> getString(R.string.key_name_left)
                    ExtraKey.RIGHT -> getString(R.string.key_name_right)
                    ExtraKey.HOME -> getString(R.string.key_name_home)
                    ExtraKey.END -> getString(R.string.key_name_end)
                    ExtraKey.PAGE_UP -> getString(R.string.key_name_pgup)
                    ExtraKey.PAGE_DOWN -> getString(R.string.key_name_pgdn)
                    ExtraKey.MINUS -> getString(R.string.key_name_minus)
                    ExtraKey.SLASH -> getString(R.string.key_name_slash)
                    ExtraKey.PIPE -> getString(R.string.key_name_pipe)
                    ExtraKey.BACKSLASH -> getString(R.string.key_name_backslash)
                    ExtraKey.TILDE -> getString(R.string.key_name_tilde)
                    ExtraKey.BACKTICK -> getString(R.string.key_name_backtick)
                    ExtraKey.UNDERSCORE -> getString(R.string.key_name_underscore)
                    ExtraKey.COLON -> getString(R.string.key_name_colon)
                    ExtraKey.SEMICOLON -> getString(R.string.key_name_semicolon)
                    ExtraKey.QUOTE -> getString(R.string.key_name_quote)
                    ExtraKey.DOUBLE_QUOTE -> getString(R.string.key_name_dquote)
                    ExtraKey.LESS -> getString(R.string.key_name_lt)
                    ExtraKey.GREATER -> getString(R.string.key_name_gt)
                    ExtraKey.LEFT_BRACE -> getString(R.string.key_name_lbrace)
                    ExtraKey.RIGHT_BRACE -> getString(R.string.key_name_rbrace)
                    ExtraKey.LEFT_BRACKET -> getString(R.string.key_name_lbracket)
                    ExtraKey.RIGHT_BRACKET -> getString(R.string.key_name_rbracket)
                    ExtraKey.LEFT_PAREN -> getString(R.string.key_name_lparen)
                    ExtraKey.RIGHT_PAREN -> getString(R.string.key_name_rparen)
                    ExtraKey.EQUALS -> getString(R.string.key_name_equals)
                    ExtraKey.PLUS -> getString(R.string.key_name_plus)
                    ExtraKey.ASTERISK -> getString(R.string.key_name_asterisk)
                    ExtraKey.AMPERSAND -> getString(R.string.key_name_ampersand)
                    ExtraKey.CARET -> getString(R.string.key_name_caret)
                    ExtraKey.PERCENT -> getString(R.string.key_name_percent)
                    ExtraKey.DOLLAR -> getString(R.string.key_name_dollar)
                    ExtraKey.HASH -> getString(R.string.key_name_hash)
                    ExtraKey.AT -> getString(R.string.key_name_at)
                    ExtraKey.BANG -> getString(R.string.key_name_bang)
                    ExtraKey.QUESTION -> getString(R.string.key_name_question)
                    ExtraKey.COMMA -> getString(R.string.key_name_comma)
                    ExtraKey.PERIOD -> getString(R.string.key_name_period)
                    else -> item.label
                },
            )
    }
