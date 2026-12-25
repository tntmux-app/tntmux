package com.tntmux.core.testing

import com.tntmux.terminal.api.KeyboardText

/*
 * Stand-ins for the keyboard model's surroundings (docs/keyboard.md, "Model tiers"): the platform's editor, and the
 * programs behind the terminal that the keyboard's bytes reach.
 */

/**
 * The platform's editor as BaseInputConnection edits it: a selection, and a composition that a
 * commit replaces.
 */
class FakeImeEditor : KeyboardText {
    private val content = StringBuilder()
    override val text
        get() = content.toString()

    override var selectionStart = 0
    override var selectionEnd = 0
    override var compositionStart = -1
    override var compositionEnd = -1
    // As the platform's without its text: a region or a selection is refused.
    var refuses = false

    override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
        var start = compositionStart
        var end = compositionEnd
        if (start < 0) {
            start = minOf(selectionStart, selectionEnd)
            end = maxOf(selectionStart, selectionEnd)
        }
        content.replace(start, end, text.toString())
        compose(start, start + text.length)
        val cursor =
            if (newCursorPosition > 0) start + text.length + newCursorPosition - 1
            else start + newCursorPosition
        select(cursor.coerceIn(0, content.length))
        return true
    }

    override fun setComposingRegion(start: Int, end: Int): Boolean {
        if (refuses) return false
        compose(
            minOf(start, end).coerceIn(0, content.length),
            maxOf(start, end).coerceIn(0, content.length),
        )
        return true
    }

    override fun finishComposingText(): Boolean {
        compose(0, 0)
        return true
    }

    override fun deleteSurroundingText(before: Int, after: Int): Boolean {
        var start = minOf(selectionStart, selectionEnd)
        var end = maxOf(selectionStart, selectionEnd)
        if (compositionStart >= 0) {
            start = minOf(start, compositionStart)
            end = maxOf(end, compositionEnd)
        }
        val from = (start - before).coerceAtLeast(0)
        if (before > 0) delete(from, start)
        val removed = start - from
        if (after > 0) delete(end - removed, (end - removed + after).coerceAtMost(content.length))
        return true
    }

    override fun setSelection(start: Int, end: Int): Boolean {
        if (refuses) return false
        // As the platform's: a selection outside the text is ignored.
        if (start in 0..content.length && end in 0..content.length) {
            selectionStart = start
            selectionEnd = end
        }
        return true
    }

    override fun replace(text: String, cursor: Int, composing: Boolean) {
        content.replace(0, content.length, text)
        compose(0, if (composing) text.length else 0)
        select(cursor)
    }

    override fun delete(start: Int, end: Int) {
        content.delete(start, end)
        fun moved(p: Int) =
            when {
                p <= start -> p
                p >= end -> p - (end - start)
                else -> start
            }
        selectionStart = moved(selectionStart)
        selectionEnd = moved(selectionEnd)
        if (compositionStart >= 0) compose(moved(compositionStart), moved(compositionEnd))
    }

    override fun select(cursor: Int) {
        selectionStart = cursor
        selectionEnd = cursor
    }

    override fun clear() = replace("")

    // An empty composition is none.
    private fun compose(start: Int, end: Int) {
        compositionStart = if (start < end) start else -1
        compositionEnd = if (start < end) end else -1
    }
}
