package com.tntmux.core.input

import kotlinx.serialization.Serializable

/**
 * A hardware keyboard's shortcut for a bound action
 * (`docs/behavior/extra-keys-and-commands.md#shortcuts-and-bindings`): an Android key code, its
 * [modifiers] ([SHORTCUT_CTRL] and the others), and the [BindingAction] id it runs. Persisted.
 */
@Serializable data class SavedKeyBinding(val key: Int, val modifiers: Int, val action: String)

const val SHORTCUT_CTRL = 1
const val SHORTCUT_ALT = 2
const val SHORTCUT_SHIFT = 4
const val SHORTCUT_META = 8
private const val MAX_KEY_CODE = 999

// Android's public key codes are the integers in the stored shortcut format.
private const val KEYCODE_CTRL_LEFT = 113
private const val KEYCODE_CTRL_RIGHT = 114
private const val KEYCODE_ALT_LEFT = 57
private const val KEYCODE_ALT_RIGHT = 58
private const val KEYCODE_SHIFT_LEFT = 59
private const val KEYCODE_SHIFT_RIGHT = 60
private const val KEYCODE_META_LEFT = 117
private const val KEYCODE_META_RIGHT = 118
private const val KEYCODE_FUNCTION = 119
private const val KEYCODE_SYM = 63
private const val KEYCODE_CAPS_LOCK = 115
private const val KEYCODE_NUM_LOCK = 143
private const val KEYCODE_SCROLL_LOCK = 116
private const val KEYCODE_F1 = 131
private const val KEYCODE_F12 = 142

/** Keys that only modify others: never a shortcut's own key. */
private val MODIFIER_KEYS =
    setOf(
        KEYCODE_CTRL_LEFT,
        KEYCODE_CTRL_RIGHT,
        KEYCODE_ALT_LEFT,
        KEYCODE_ALT_RIGHT,
        KEYCODE_SHIFT_LEFT,
        KEYCODE_SHIFT_RIGHT,
        KEYCODE_META_LEFT,
        KEYCODE_META_RIGHT,
        KEYCODE_FUNCTION,
        KEYCODE_SYM,
        KEYCODE_CAPS_LOCK,
        KEYCODE_NUM_LOCK,
        KEYCODE_SCROLL_LOCK,
    )

/** Whether [key] only modifies others (Ctrl, Shift, Caps Lock…). */
fun isModifierKey(key: Int): Boolean = key in MODIFIER_KEYS

/**
 * Whether [key] with [modifiers] may be a shortcut: a function key, or Ctrl, Alt, or Meta with a
 * key that isn't itself a modifier. Plain typing and Shift's capitals always reach the terminal.
 */
fun isShortcut(key: Int, modifiers: Int): Boolean =
    key in 1..MAX_KEY_CODE &&
        !isModifierKey(key) &&
        modifiers in 0..15 &&
        (key in KEYCODE_F1..KEYCODE_F12 ||
            modifiers and (SHORTCUT_CTRL or SHORTCUT_ALT or SHORTCUT_META) != 0)

fun bindingAction(id: String): BindingAction? = BindingAction.entries.firstOrNull { it.id == id }

/**
 * [action] on [key] with [modifiers] alone: the action's earlier shortcut, and the shortcut's
 * earlier action, give way.
 */
fun List<SavedKeyBinding>.bound(
    action: BindingAction,
    key: Int,
    modifiers: Int,
): List<SavedKeyBinding> =
    filterNot { it.action == action.id || (it.key == key && it.modifiers == modifiers) } +
        SavedKeyBinding(key, modifiers, action.id)

/** Without [action]'s shortcut. */
fun List<SavedKeyBinding>.unbound(action: BindingAction): List<SavedKeyBinding> = filterNot {
    it.action == action.id
}

/** The action [key] with [modifiers] already runs, other than [action]. */
fun List<SavedKeyBinding>.takenBy(action: BindingAction, key: Int, modifiers: Int): BindingAction? =
    firstOrNull {
        it.key == key && it.modifiers == modifiers && it.action != action.id
    }
    ?.let { bindingAction(it.action) }

/**
 * Whether a write may save [bindings]: shortcuts of known actions, each chord and each action once.
 */
fun validKeyBindings(bindings: List<SavedKeyBinding>): Boolean =
    bindings.distinctBy { it.key to it.modifiers }.size == bindings.size &&
        bindings.distinctBy { it.action }.size == bindings.size &&
        bindings.all { isShortcut(it.key, it.modifiers) && bindingAction(it.action) != null }

/**
 * Another build's shortcuts as this one reads them: those with an action or key it doesn't know are
 * dropped (and by its next save), and a chord's or an action's first binding wins.
 */
fun readableKeyBindings(bindings: List<SavedKeyBinding>): List<SavedKeyBinding> =
    bindings
        .filter { isShortcut(it.key, it.modifiers) && bindingAction(it.action) != null }
        .distinctBy { it.key to it.modifiers }
        .distinctBy { it.action }
