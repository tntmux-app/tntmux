package com.tntmux.terminal.engine

import com.tntmux.core.input.ExtraKey
import com.tntmux.core.workspace.LatchingModifierManager
import com.tntmux.terminal.input.nativeCode

fun dispatchTerminalExtraKey(
    key: ExtraKey,
    modifiers: LatchingModifierManager,
    dispatchKey: (mask: Int, code: Int) -> Unit,
    dispatchCharacter: (mask: Int, code: Int) -> Unit,
) {
    val mask = modifiers.latch.value.mask
    val character = key.characterCode
    if (character != null) dispatchCharacter(mask, character)
    else dispatchKey(mask, key.nativeCode())
    modifiers.clearTransients()
}
