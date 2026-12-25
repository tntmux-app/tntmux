package com.tntmux.terminal.termlib

/**
 * Termux's control byte for Ctrl with [codepoint]
 * (`docs/behavior/extra-keys-and-commands.md#extra-keys-and-macros`): a letter's C0 byte (i, j, and
 * m too, which give Tab, LF, and CR), `NUL` for space or 2, `ESC` for `[` or 3, `FS` for `\` or 4,
 * `GS` for `]` or 5, `RS` for `^` or 6, `US` for `_`, 7, or `/`, and `DEL` for 8. Null for any
 * other character, which keeps libvterm's encoding.
 */
internal fun controlByte(codepoint: Int): Int? =
    when (codepoint) {
        in 'a'.code..'z'.code -> codepoint - 'a'.code + 1
        in 'A'.code..'Z'.code -> codepoint - 'A'.code + 1
        ' '.code,
        '2'.code -> 0
        '['.code,
        '3'.code -> 0x1B
        '\\'.code,
        '4'.code -> 0x1C
        ']'.code,
        '5'.code -> 0x1D
        '^'.code,
        '6'.code -> 0x1E
        '_'.code,
        '7'.code,
        '/'.code -> 0x1F
        '8'.code -> 0x7F
        else -> null
    }

/**
 * [dispatch]es [codepoint] with [modifiers] (1 Shift, 2 Alt, 4 Ctrl), Ctrl's control byte in its
 * place: then Alt alone remains, prefixing Esc, rather than libvterm's `CSI … u` form, which most
 * programs don't read.
 */
internal inline fun dispatchControlled(
    modifiers: Int,
    codepoint: Int,
    dispatch: (Int, Int) -> Unit,
) {
    val control = if (modifiers and 4 != 0) controlByte(codepoint) else null
    if (control != null) dispatch(modifiers and 2, control) else dispatch(modifiers, codepoint)
}
