package com.tntmux.terminal.input

import com.tntmux.core.input.ExtraKey
import org.connectbot.terminal.VTermKey

/** Map non-character keys to libvterm at the adapter boundary. */
fun ExtraKey.nativeCode(): Int =
    when (this) {
        ExtraKey.ESCAPE -> VTermKey.ESCAPE
        ExtraKey.TAB -> VTermKey.TAB
        ExtraKey.ENTER -> VTermKey.ENTER
        ExtraKey.BACKSPACE -> VTermKey.BACKSPACE
        ExtraKey.INSERT -> VTermKey.INS
        ExtraKey.DELETE -> VTermKey.DEL
        ExtraKey.UP -> VTermKey.UP
        ExtraKey.DOWN -> VTermKey.DOWN
        ExtraKey.LEFT -> VTermKey.LEFT
        ExtraKey.RIGHT -> VTermKey.RIGHT
        ExtraKey.HOME -> VTermKey.HOME
        ExtraKey.END -> VTermKey.END
        ExtraKey.PAGE_UP -> VTermKey.PAGEUP
        ExtraKey.PAGE_DOWN -> VTermKey.PAGEDOWN
        ExtraKey.F1 -> VTermKey.FUNCTION_0 + 1
        ExtraKey.F2 -> VTermKey.FUNCTION_0 + 2
        ExtraKey.F3 -> VTermKey.FUNCTION_0 + 3
        ExtraKey.F4 -> VTermKey.FUNCTION_0 + 4
        ExtraKey.F5 -> VTermKey.FUNCTION_0 + 5
        ExtraKey.F6 -> VTermKey.FUNCTION_0 + 6
        ExtraKey.F7 -> VTermKey.FUNCTION_0 + 7
        ExtraKey.F8 -> VTermKey.FUNCTION_0 + 8
        ExtraKey.F9 -> VTermKey.FUNCTION_0 + 9
        ExtraKey.F10 -> VTermKey.FUNCTION_0 + 10
        ExtraKey.F11 -> VTermKey.FUNCTION_0 + 11
        ExtraKey.F12 -> VTermKey.FUNCTION_0 + 12
        else -> error("Character keys use their codepoint")
    }
