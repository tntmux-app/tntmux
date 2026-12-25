package com.tntmux.core.workspace

import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.bindingAction
import com.tntmux.core.model.SavedPreferences

/** The action [key] with [modifiers] runs: bound, and one this build knows. */
fun SavedPreferences.shortcutAction(key: Int, modifiers: Int): BindingAction? =
    keyBindings
        .firstOrNull { it.key == key && it.modifiers == modifiers }
        ?.let { bindingAction(it.action) }
