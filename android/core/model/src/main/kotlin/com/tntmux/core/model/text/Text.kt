package com.tntmux.core.model.text

/**
 * Allows ordinary Unicode text while rejecting code points that can alter visual ordering,
 * introduce hidden line boundaries, or have no stable glyph. Iterating by code point retains valid
 * supplementary characters and rejects only unpaired surrogate code units.
 */
fun String.isDisplaySafe(): Boolean {
    var index = 0
    while (index < length) {
        val codePoint = Character.codePointAt(this, index)
        when (Character.getType(codePoint)) {
            Character.CONTROL.toInt(),
            Character.FORMAT.toInt(),
            Character.LINE_SEPARATOR.toInt(),
            Character.PARAGRAPH_SEPARATOR.toInt(),
            Character.SURROGATE.toInt(),
            Character.PRIVATE_USE.toInt(),
            Character.UNASSIGNED.toInt() -> return false
        }
        index += Character.charCount(codePoint)
    }
    return true
}
