package com.tntmux.core.input

import kotlinx.serialization.Serializable

/**
 * An extra key that types [text]: [id] is its row id (`macro_` and a number), [label] its key's. A
 * macro lives in the row: removing its key deletes it.
 */
@Serializable data class SavedMacro(val id: String, val label: String, val text: String)

internal const val MAX_MACRO_LABEL = 12
internal const val MAX_MACRO_TEXT = 1024

private val MACRO_ID = Regex("macro_[1-9][0-9]{0,5}")

/** A macro as a key of the row. */
data class MacroKey(val macro: SavedMacro) : ExtraKeyItem {
    override val id: String
        get() = macro.id

    override val label: String
        get() = macro.label

    override val group: ExtraKeyGroup
        get() = ExtraKeyGroup.MACROS
}

/**
 * What keeps [label] from being a key's: blank, too long, spaces at its ends, or a line break or
 * other control.
 */
fun macroLabelProblem(label: String): String? =
    when {
        label.isBlank() -> "A key needs a label."
        label.length > MAX_MACRO_LABEL -> "At most $MAX_MACRO_LABEL characters."
        label.trim() != label || label.any(Char::isISOControl) ->
            "No spaces at the ends, and no line breaks."
        else -> null
    }

/** What keeps [text] from being typed: nothing to type, or too much. */
fun macroTextProblem(text: String): String? =
    when {
        text.isEmpty() -> "Enter the text the key types."
        text.length > MAX_MACRO_TEXT -> "At most $MAX_MACRO_TEXT characters."
        else -> null
    }

private fun SavedMacro.valid() =
    MACRO_ID.matches(id) && macroLabelProblem(label) == null && macroTextProblem(text) == null

/** Writes are strict: each macro valid, ids distinct, no more than the row's keys. */
fun validMacros(macros: List<SavedMacro>): Boolean =
    macros.size <= MAX_EXTRA_KEYS &&
        macros.distinctBy { it.id }.size == macros.size &&
        macros.all { it.valid() }

/**
 * Another build's macros (other limits, a hand edit): the invalid are skipped and an id's first
 * wins, never fatal.
 */
fun readableMacros(macros: List<SavedMacro>): List<SavedMacro> =
    macros.filter { it.valid() }.distinctBy { it.id }.take(MAX_EXTRA_KEYS)

/** A new macro's id, after the highest of [keys]' macros. */
fun newMacroId(keys: List<ExtraKeyItem>): String =
    "macro_${keys.filterIsInstance<MacroKey>().maxOfOrNull { it.id.removePrefix("macro_").toInt() }?.plus(1) ?: 1}"

/** The row's macros, saved beside its ids. */
fun List<ExtraKeyItem>.macros(): List<SavedMacro> = filterIsInstance<MacroKey>().map { it.macro }

/** A macro's text as typed: a line break, however written, is Enter (CR). */
fun typedMacroText(text: String): String = text.replace("\r\n", "\r").replace('\n', '\r')

/** Whether the row has room for another key, a new macro's. */
fun List<ExtraKeyItem>.canAddMacro(): Boolean = size < MAX_EXTRA_KEYS

/**
 * The row with a macro: the one with [id] typing [text] under [label], or with no [id] a new one
 * last. An [id] no longer in the row changes nothing.
 */
fun List<ExtraKeyItem>.withMacro(id: String?, label: String, text: String): List<ExtraKeyItem> =
    if (id == null) this + MacroKey(SavedMacro(newMacroId(this), label, text))
    else map { if (it is MacroKey && it.id == id) MacroKey(SavedMacro(id, label, text)) else it }
