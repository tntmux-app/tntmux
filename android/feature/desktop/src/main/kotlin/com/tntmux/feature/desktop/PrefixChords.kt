package com.tntmux.feature.desktop

import android.view.KeyEvent
import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SHORTCUT_SHIFT
import com.tntmux.core.workspace.TmuxManageKind

/**
 * tmux's prefix key, C-b: a hardware keyboard's Ctrl+B arms it
 * (`docs/behavior/extra-keys-and-commands.md#command-palette-and-prefix-chords`).
 */
internal fun isPrefix(key: Int, modifiers: Int): Boolean =
    key == KeyEvent.KEYCODE_B && modifiers == SHORTCUT_CTRL

/**
 * What tmux's default binding for [char] does after the prefix, as the app does it: `c` a new
 * window, `n` and `p` the next and previous window, `%` and `"` a split beside or below, `z` zoom,
 * `x` and `&` Kill pane… and Kill window… (confirmed, as tmux's confirm-before), `,` and `$` a
 * window's or session's rename, and `:` (tmux's command prompt) or `?` (its key list) the command
 * palette. Null for any other key, or one with Ctrl, Alt or Meta among its [modifiers] (Shift is
 * part of the character), which tmux would ignore.
 */
internal fun prefixCommand(char: Int, modifiers: Int): PaletteCommand? =
    if ((modifiers and SHORTCUT_SHIFT.inv()) != 0) null
    else
        when (char) {
            'c'.code -> PaletteCommand.Action(BindingAction.NEW_WINDOW)
            'n'.code -> PaletteCommand.Action(BindingAction.NEXT_WINDOW)
            'p'.code -> PaletteCommand.Action(BindingAction.PREVIOUS_WINDOW)
            '%'.code -> PaletteCommand.Action(BindingAction.SPLIT_BESIDE)
            '"'.code -> PaletteCommand.Action(BindingAction.SPLIT_BELOW)
            'z'.code -> PaletteCommand.Action(BindingAction.ZOOM_PANE)
            ':'.code,
            '?'.code -> PaletteCommand.Action(BindingAction.PALETTE)
            'x'.code -> PaletteCommand.Manage(TmuxManageKind.KILL_PANE)
            '&'.code -> PaletteCommand.Manage(TmuxManageKind.KILL_WINDOW)
            ','.code -> PaletteCommand.Manage(TmuxManageKind.RENAME_WINDOW)
            '$'.code -> PaletteCommand.Manage(TmuxManageKind.RENAME_SESSION)
            else -> null
        }
