package com.tntmux.terminal.input

import com.tntmux.terminal.api.KeyboardKey
import com.tntmux.terminal.api.KeyboardLine
import com.tntmux.terminal.api.KeyboardModel
import com.tntmux.terminal.api.KeyboardOutput
import com.tntmux.terminal.api.KeyboardText
import com.tntmux.terminal.api.isMaskedEcho
import com.tntmux.terminal.api.isPasswordMaskChar

/** Upper bound on deleteSurroundingText's lengths: real keyboards send single digits. */
private const val MAX_DELETE_SURROUNDING = 4096

/** How much of the line the editor keeps. */
private const val MAX_EDITABLE_CONTEXT = 1024
private val LINE_BREAKS = charArrayOf('\n', '\r')

/** [text]'s end, as much as the editor keeps, never starting inside a surrogate pair. */
fun editableTail(text: String): String {
    if (text.length <= MAX_EDITABLE_CONTEXT) return text
    var start = text.length - MAX_EDITABLE_CONTEXT
    if (Character.isLowSurrogate(text[start])) start++
    return text.substring(start)
}

/**
 * The keyboard model (docs/keyboard.md, "Where the code lives") of one editor view, with Keyboard
 * suggestions: whether the line has settled, and the model of the connection the keyboard last
 * called (else the newest), the only one the desktop's checks reach. A new view gets a new model,
 * so none of this outlives the view.
 */
class TerminalKeyboardModel : KeyboardModel {
    // False from input, whose echo may yet change the line, until it settles (the desktop's watch,
    // after input): a fresh
    // editor starts empty meanwhile.
    override var lineSettled = true
        private set

    private var line: TerminalLineEditor? = null

    override var keepsEditable = false
        internal set

    // The shortcut mode's editor holds nothing: termlib sends the model's keys with the sticky
    // modifier, so a retype of the
    // line would become shortcuts (invariant 8 in docs/keyboard.md, "Invariants"), and the
    // keyboard's predictions start
    // afresh.
    override fun initialLine(lineBeforeCursor: String, shortcut: Boolean) =
        if (lineSettled && !shortcut) editableTail(lineBeforeCursor) else ""

    override fun connect(
        text: KeyboardText?,
        output: KeyboardOutput?,
        line: String,
    ): KeyboardLine? {
        this.line =
            if (text == null || output == null) null
            else TerminalLineEditor(text, output, this).also { it.hold(line) }
        return this.line
    }

    override fun reset() {
        line?.reset()
    }

    override fun awaitLine() {
        lineSettled = false
    }

    override fun holdSettledLine(textBeforeCursor: String, command: String, unchanged: Boolean) {
        lineSettled = true
        line?.settledUnchanged(textBeforeCursor, command, unchanged)
    }

    override fun validate(textBeforeCursor: String, command: String) {
        line?.validate(textBeforeCursor, command)
    }

    override val holdsText: Boolean
        get() = line?.holdsText == true

    override val hasUnconfirmedText: Boolean
        get() = line?.hasUnconfirmedText == true

    // The platform can make a connection and then drop it unused, its start overtaken by another on
    // a busy system (Android's
    // "finished by someone else"): the keyboard stays on the one before, which the checks have
    // missed since.
    override fun follow(line: KeyboardLine): Boolean {
        if (line === this.line) return true
        this.line = line as TerminalLineEditor
        return false
    }
}

/**
 * One connection's model: the editor's text is the terminal's line before its cursor and the
 * keyboard's words since, and each keyboard call becomes the keys that make the terminal's line
 * follow it, sent through [terminal].
 */
internal class TerminalLineEditor(
    private val ime: KeyboardText,
    terminal: KeyboardOutput,
    private val model: TerminalKeyboardModel,
) : KeyboardLine {
    // What goes to the terminal changes its line, whose echo may not show yet: until the screen
    // catches up, a fresh
    // editor waits for the line rather than hold one this input is still changing, and the desktop
    // watches it.
    private val output =
        object : KeyboardOutput by terminal {
            override fun backspaces(count: Int) {
                terminal.awaitLine()
                terminal.backspaces(count)
            }

            override fun type(text: String) {
                terminal.awaitLine()
                terminal.type(text)
            }

            // Multi-line text (the clipboard chip's) is a bracketed paste when the program takes
            // one, so its lines aren't each
            // submitted; else its line breaks are Enters, as a line break alone always is
            // (docs/keyboard.md,
            // "Capabilities").
            override fun commit(text: String) {
                terminal.awaitLine()
                val lines = text.any { it in LINE_BREAKS } && text.any { it !in LINE_BREAKS }
                if (!lines || terminal.shortcutModifiers || !terminal.paste(text))
                    terminal.commit(text)
            }
        }

    // What the editor holds, and what the keyboard is told of it.
    private var composingText = ""
    private var committedContext = ""
    private var committedContextConfirmed = false
    private var awaitingPostEnterCommitReplay = false
    private var postEnterSubmittedText: String? = null
    private var shortcutSubmittedText: String? = null
    private var batchEditDepth = 0
    private var selectionUpdatePending = false

    // A check left the line to the keyboard's edit (a batch, a composition, the delete gesture's
    // range): the desktop checks
    // again once it is done.
    private var checkDeferred = false

    // The token of a keyboard monitoring the text (SwiftKey), which expects every change pushed, or
    // -1.
    private var monitorToken = -1

    // The editor's text when it last held only the terminal's line (read from it, less the
    // Backspaces sent at its end), and
    // its committed text when the screen last ended with it: that line, or its words once echoed
    // whole.
    private var lineText: String? = null
    private var echoedText: String? = null

    // Whether the editor holds only the terminal's line, or nothing, and so follows the line as it
    // changes.
    private val holdsOnlyLine: Boolean
        get() = composingText.isEmpty() && ime.text.let { it.isEmpty() || it == lineText }

    // The terminal's own line isn't the keyboard's text to end.
    val holdsText: Boolean
        get() = ime.text.isNotEmpty() && !holdsOnlyLine || awaitingPostEnterCommitReplay

    // Unconfirmed composition or committed words already held before the current edit sends keys.
    val hasUnconfirmedText: Boolean
        get() =
            composingText.isNotEmpty() ||
                (committedContext.isNotEmpty() && !committedContextConfirmed)

    override fun beginBatchEdit(): Boolean {
        batchEditDepth++
        return true
    }

    override fun endBatchEdit(): Boolean {
        if (batchEditDepth > 0) batchEditDepth--
        if (batchEditDepth == 0 && selectionUpdatePending) {
            selectionUpdatePending = false
            reportSelection()
        }
        if (batchEditDepth == 0) resumeDeferredCheck()
        return batchEditDepth > 0
    }

    override fun monitor(token: Int) {
        monitorToken = token
    }

    private fun scheduleSelectionUpdate() {
        if (batchEditDepth > 0) selectionUpdatePending = true else reportSelection()
    }

    private fun reportSelection() {
        val length = ime.text.length
        val start = ime.selectionStart
        if (keptFrom in 0 until length && start == length && ime.selectionEnd == start) {
            // The input method manager passes on only a change, and the end is what it last
            // reported: so the keyboard
            // hears its cursor reach where it asked, then come back to the end. (Not if the text
            // has changed under it.)
            output.report(keptFrom, keptFrom, ime.compositionStart, ime.compositionEnd)
        }
        keptFrom = -1
        output.report(
            ime.selectionStart.coerceAtLeast(0),
            ime.selectionEnd.coerceAtLeast(0),
            ime.compositionStart,
            ime.compositionEnd,
        )
        // A monitoring keyboard won't ask again, so every change is pushed.
        if (monitorToken >= 0) output.pushText(monitorToken)
        resumeDeferredCheck()
    }

    private fun resumeDeferredCheck() {
        if (
            !checkDeferred ||
                composingText.isNotEmpty() ||
                ime.selectionStart != ime.selectionEnd ||
                editing
        )
            return
        checkDeferred = false
        output.awaitLine()
    }

    // The terminal's cursor stays at the end of the editor's text, and so does the keyboard's
    // ([setSelection]); but a
    // range it selects or a word it re-opens can be elsewhere. So an edit there goes out as the
    // editor's whole change:
    // Backspaces back to its first changed character, then the rest, as a commit's already does.
    private fun editsAtEnd(composition: Boolean): Boolean {
        val length = ime.text.length
        val composingStart = ime.compositionStart
        if (composition && composingStart >= 0)
            return maxOf(composingStart, ime.compositionEnd) == length
        val start = ime.selectionStart
        return start < 0 || start == length && ime.selectionEnd == length
    }

    private fun composingSpanText(): String {
        val start = ime.compositionStart
        val end = ime.compositionEnd
        if (start < 0) return ""
        return ime.text.substring(minOf(start, end), maxOf(start, end))
    }

    // The editor's text the terminal shows before its cursor, less a composition at its end (whose
    // echo the cursor check
    // strips).
    private fun projectedContext(): String {
        val composing = composingSpanText()
        val text = ime.text
        return if (composing.isNotEmpty() && editsAtEnd(composition = true))
            text.substring(0, text.length - composing.length)
        else text
    }

    // The length of [projected]'s and [text]'s common start, never splitting a surrogate pair.
    private fun projectedPrefixLength(projected: String, text: String): Int {
        var length = 0
        val limit = minOf(projected.length, text.length)
        while (length < limit && projected[length] == text[length]) length++
        if (length in 1 until projected.length && Character.isLowSurrogate(projected[length]))
            length--
        return length
    }

    // The editor's text from [kept] on is the keyboard's now (retyped, deleted or re-opened): the
    // line it held, and the text
    // last echoed, end there at most, so they always start the editor's text.
    private fun keepLineBefore(kept: Int) {
        lineText = lineText?.take(kept)
        echoedText = echoedText?.take(kept)
    }

    // The editor keeps the line the terminal's cursor is on: what follows a committed line break
    // (the line it ended was
    // submitted), and at most [MAX_EDITABLE_CONTEXT] chars of it. The held line and the echoed text
    // lose its start too.
    private fun trimEditableContext() {
        val text = ime.text
        var deleteEnd = text.lastIndexOfAny(LINE_BREAKS) + 1
        if (text.length - deleteEnd > MAX_EDITABLE_CONTEXT) {
            deleteEnd = text.length - MAX_EDITABLE_CONTEXT
            if (Character.isLowSurrogate(text[deleteEnd])) deleteEnd++
        }
        if (deleteEnd == 0) return
        lineText = lineText?.drop(deleteEnd)
        echoedText = echoedText?.drop(deleteEnd)
        ime.delete(0, deleteEnd)
        ime.select(ime.text.length)
    }

    private fun clearEditableContext() {
        reset()
        output.report(0, 0, -1, -1)
    }

    // Typing and composition (docs/keyboard.md, "Capabilities"), with Enter's replay and the
    // shortcut mode's character.
    override fun setComposingText(
        text: CharSequence,
        bounded: String,
        newCursorPosition: Int,
    ): Boolean {
        if (output.forceAscii && output.shortcutModifiers && bounded.isNotEmpty()) {
            ime.setComposingText(text, newCursorPosition)
            output.commit(bounded)
            shortcutSubmittedText = bounded
            clearEditableContext()
            output.finishShortcut(restartWhenStillActive = true)
            return true
        }
        if (
            awaitingPostEnterCommitReplay &&
                bounded.isNotEmpty() &&
                bounded == postEnterSubmittedText
        ) {
            // Some keyboards replay the just-submitted composition after Enter: it is ignored, and
            // the keyboard restarts
            // to drop its composition.
            ime.setComposingText(text, newCursorPosition)
            awaitingPostEnterCommitReplay = false
            postEnterSubmittedText = null
            clearEditableContext()
            restartForLine()
            return true
        }
        if (awaitingPostEnterCommitReplay && bounded.isNotEmpty()) {
            awaitingPostEnterCommitReplay = false
            postEnterSubmittedText = null
        }
        if (!editsAtEnd(composition = true)) {
            val before = ime.text
            ime.setComposingText(text, newCursorPosition)
            projectEditableChange(before)
            return true
        }
        ime.setComposingText(text, newCursorPosition)
        scheduleSelectionUpdate()
        if (bounded == composingText) return true
        when {
            // The keyboard cleared its composition: the terminal's copy goes.
            bounded.isEmpty() ->
                output.backspaces(composingText.codePointCount(0, composingText.length))
            bounded.startsWith(composingText) ->
                output.type(bounded.substring(composingText.length))
            composingText.startsWith(bounded) -> {
                val removed = composingText.substring(bounded.length)
                output.backspaces(removed.codePointCount(0, removed.length))
            }
            else -> {
                // Rewritten from where it first differs, as the composition is on the terminal's
                // line.
                val kept = projectedPrefixLength(composingText, bounded)
                output.backspaces(composingText.codePointCount(kept, composingText.length))
                output.type(bounded.substring(kept))
            }
        }
        composingText = bounded
        return true
    }

    override fun finishComposingText(): Boolean {
        ime.finishComposingText()
        composingText = ""
        trimEditableContext()
        committedContext = ime.text
        committedContextConfirmed = false
        scheduleSelectionUpdate()
        return true
    }

    override fun commitText(text: String, newCursorPosition: Int): Boolean {
        if (shortcutSubmittedText == text) {
            shortcutSubmittedText = null
            clearEditableContext()
            return true
        }
        val previousEditable = ime.text
        val committedEdit = committedEditableText(text)
        val retainCommittedContext = !output.shortcutModifiers
        val previousComposingText = composingText
        // Only a composition at the editor's end is the text just before the terminal's cursor.
        val compositionAtEnd = editsAtEnd(composition = true)
        if (awaitingPostEnterCommitReplay && text == postEnterSubmittedText) {
            // Some keyboards replay the just-submitted composition after Enter: it is ignored, so
            // the shell's text stays
            // committed, and the keyboard restarts to drop the stale composition.
            awaitingPostEnterCommitReplay = false
            postEnterSubmittedText = null
            clearEditableContext()
            restartForLine()
            return true
        }
        awaitingPostEnterCommitReplay = false
        postEnterSubmittedText = null
        if (previousComposingText.isNotEmpty() && compositionAtEnd) {
            // The composition is already on the terminal's line; only what differs from it goes
            // out, so a word committed
            // as composed sends nothing more.
            val kept = projectedPrefixLength(previousComposingText, text)
            output.backspaces(
                previousComposingText.codePointCount(kept, previousComposingText.length),
            )
            if (kept < text.length) output.commit(text.substring(kept))
        } else if (previousEditable != committedEdit) {
            replaceCommittedContext(previousEditable, committedEdit)
        }
        composingText = ""
        if (retainCommittedContext) {
            ime.replace(committedEdit)
            trimEditableContext()
            committedContext = ime.text
            committedContextConfirmed = false
            scheduleSelectionUpdate()
        } else {
            clearEditableContext()
            // Clearing the selection isn't enough for every keyboard to forget its predictions
            // (Gboard would carry a
            // shortcut such as Ctrl+A into its next candidate): the connection restarts, so the
            // next character starts
            // from an empty context.
            output.finishShortcut(restartWhenStillActive = true)
        }
        return true
    }

    // Corrections: a word re-opened, replaced, or rewritten from where it differs.
    override fun setComposingRegion(start: Int, end: Int): Boolean {
        if (maxOf(start, end) > ime.text.length) {
            // A region past the editor's text is one it no longer has: the keyboard starts afresh
            // instead.
            restartForLine()
            return false
        }
        val (from, to) = wholeCharacters(ime.text, start, end)
        val result = ime.setComposingRegion(from, to)
        if (result) {
            keepLineBefore(from)
            // A region the keyboard re-opens is already on the terminal's line, and is the
            // composition from now on.
            composingText = composingSpanText()
            committedContext = projectedContext()
            scheduleSelectionUpdate()
        }
        return result
    }

    override fun replaceText(start: Int, end: Int, text: String, newCursorPosition: Int): Boolean {
        // In the shortcut mode, whose editor holds nothing, a replacement is the shortcut's
        // character, as a commit is.
        if (output.shortcutModifiers) return commitText(text, newCursorPosition)
        // A range past the editor's text is one it no longer has (a suggestion from before the
        // editor took a shorter row,
        // say): the keyboard starts afresh, as for such a region, rather than the text going out
        // where the range ends.
        if (maxOf(start, end) > ime.text.length) {
            restartForLine()
            return false
        }
        val previousEditable = ime.text
        val replacement = replacementEditableText(previousEditable, start, end, text)
        if (previousEditable != replacement) replaceCommittedContext(previousEditable, replacement)
        composingText = ""
        ime.replace(replacement)
        trimEditableContext()
        committedContext = ime.text
        committedContextConfirmed = false
        scheduleSelectionUpdate()
        return true
    }

    private fun replaceCommittedContext(previous: String, current: String) {
        val common = projectedPrefixLength(previous, current)
        keepLineBefore(common)
        val removed = previous.substring(common)
        output.backspaces(removed.codePointCount(0, removed.length))
        output.commit(current.substring(common))
    }

    private fun committedEditableText(text: String): String {
        val composingStart = ime.compositionStart
        val composingEnd = ime.compositionEnd
        val selectionStart = ime.selectionStart
        val selectionEnd = ime.selectionEnd
        val (start, end) =
            when {
                composingStart >= 0 ->
                    minOf(composingStart, composingEnd) to maxOf(composingStart, composingEnd)
                selectionStart >= 0 ->
                    minOf(selectionStart, selectionEnd) to maxOf(selectionStart, selectionEnd)
                else -> ime.text.length to ime.text.length
            }
        return replacementEditableText(ime.text, start, end, text)
    }

    // The editor's text with a commit or replacement. Its cursor stays at the end, where the
    // terminal's is, wherever the
    // keyboard asks for it (edits only at the end: docs/keyboard.md, "Capabilities"), as
    // [setSelection] keeps it.
    private fun replacementEditableText(
        previous: String,
        replacementStart: Int,
        replacementEnd: Int,
        replacement: String,
    ): String {
        val (start, end) = wholeCharacters(previous, replacementStart, replacementEnd)
        return previous.replaceRange(start, end, replacement)
    }

    // [start, end) of [text], widened to whole characters: the terminal never holds half of a
    // surrogate pair, so the
    // editor mustn't either.
    private fun wholeCharacters(text: String, start: Int, end: Int): Pair<Int, Int> {
        var from = minOf(start, end).coerceIn(0, text.length)
        var to = maxOf(start, end).coerceIn(from, text.length)
        if (
            from in 1 until text.length &&
                Character.isLowSurrogate(text[from]) &&
                Character.isHighSurrogate(text[from - 1])
        )
            from--
        if (
            to in 1 until text.length &&
                Character.isLowSurrogate(text[to]) &&
                Character.isHighSurrogate(text[to - 1])
        )
            to++
        return from to to
    }

    // Deletion at the end: the keyboard's deletions and Backspace key.
    override fun deleteSurroundingText(before: Int, after: Int): Boolean {
        // Keyboards often send (0, 0) for Backspace.
        if (after == 0 && before == 0) return output.deleteKey()
        if (!editsAtEnd(composition = false) || composingText.isNotEmpty()) {
            // A deletion away from the end, or before a composition (which it leaves alone), goes
            // out as the editor's change.
            val previous = ime.text
            ime.deleteSurroundingText(before, after)
            projectEditableChange(previous)
            return true
        }
        // At the end, the terminal takes plain Backspaces, one per character (a surrogate pair is
        // one), and the editor keeps
        // the rest of the line: the keyboard's delete gesture reads it. A pair the count would
        // split goes whole from the
        // editor too, as from the terminal.
        val heldOnlyLine = holdsOnlyLine
        awaitingPostEnterCommitReplay = false
        postEnterSubmittedText = null
        val text = ime.text
        val cursor = ime.selectionStart.coerceIn(0, text.length)
        val split =
            if (
                before in 1 until cursor &&
                    Character.isSurrogatePair(text[cursor - before - 1], text[cursor - before])
            )
                1
            else 0
        output.backspaces(
            codePointsBeforeCursor(before.coerceIn(0, MAX_DELETE_SURROUNDING) + split),
        )
        ime.deleteSurroundingText(before + split, after)
        deletedAtEnd(heldOnlyLine)
        scheduleSelectionUpdate()
        return true
    }

    // As deleteSurroundingText, with the lengths in characters rather than chars, counted from
    // either side of the
    // selection and any composition, which it leaves alone, as the platform's. A negative length,
    // or nothing, deletes
    // nothing (as the platform's: not the Backspace a delete of nothing in chars is).
    override fun deleteSurroundingTextInCodePoints(before: Int, after: Int): Boolean {
        if (before < 0 || after < 0 || before == 0 && after == 0) return true
        val text = ime.text
        var start = minOf(ime.selectionStart, ime.selectionEnd).coerceAtLeast(0)
        var end = maxOf(ime.selectionStart, ime.selectionEnd).coerceAtLeast(start)
        val composingStart = ime.compositionStart
        val composingEnd = ime.compositionEnd
        if (composingStart >= 0) {
            start = minOf(start, composingStart, composingEnd)
            end = maxOf(end, composingStart, composingEnd)
        }
        var from = start
        repeat(before.coerceAtMost(MAX_DELETE_SURROUNDING)) {
            from -=
                if (from > 1 && Character.isSurrogatePair(text[from - 2], text[from - 1])) 2 else 1
        }
        var to = end
        repeat(after.coerceAtMost(MAX_DELETE_SURROUNDING)) {
            to +=
                if (to + 1 < text.length && Character.isSurrogatePair(text[to], text[to + 1])) 2
                else 1
        }
        return deleteSurroundingText(start - from, to - end)
    }

    override fun sendKey(key: KeyboardKey, deliver: () -> Boolean): Boolean {
        if (key.delete && !editsAtEnd(composition = false)) {
            // Away from the editor's end, the keyboard's Backspace (Gboard sends it as a key)
            // deletes at the keyboard's
            // cursor, and goes out as the editor's change.
            if (key.down) {
                val before = ime.text
                val start = ime.selectionStart
                val end = ime.selectionEnd
                if (start != end) {
                    ime.delete(minOf(start, end), maxOf(start, end))
                } else if (start > 0) {
                    // Before the cursor, as an editor's Backspace, even inside a composition.
                    ime.delete(Character.offsetByCodePoints(before, start, -1), start)
                }
                projectEditableChange(before)
            }
            return true
        }
        val submitted = composingText.takeIf { key.down && key.enter && it.isNotEmpty() }
        // A Backspace at the end, with nothing composed, deletes the editor's last character as the
        // terminal's, and the
        // editor keeps the rest (the keyboard's delete gesture reads it). Not with a modifier, its
        // own or a sticky one:
        // then it is another key to the terminal.
        val deletesAtEnd =
            key.down &&
                key.delete &&
                composingText.isEmpty() &&
                ime.text.isNotEmpty() &&
                key.plain &&
                output.modifierMask == 0
        // So does a modifier alone, which sends the terminal nothing: cleared, the editor would end
        // the keyboard's Shift
        // before the word it capitalizes (Gboard's Shift is a key). Any other key clears the
        // editor, so the
        // keyboard doesn't take terminal input as suggestion candidates.
        model.keepsEditable = deletesAtEnd || key.modifier
        val result =
            try {
                deliver()
            } finally {
                model.keepsEditable = false
            }
        if (key.down) {
            // So does a key the terminal took, even one that sends nothing to echo (Shift).
            output.awaitLine()
            awaitingPostEnterCommitReplay = key.enter
            postEnterSubmittedText = submitted
            if (key.modifier) return result
            if (deletesAtEnd && result) {
                val heldOnlyLine = holdsOnlyLine
                val text = ime.text
                ime.delete(Character.offsetByCodePoints(text, text.length, -1), text.length)
                ime.select(ime.text.length)
                deletedAtEnd(heldOnlyLine)
                scheduleSelectionUpdate()
            } else {
                clearEditableContext()
            }
        }
        return result
    }

    // After a deletion at the end, with nothing composed, the editor is still the line's if it was
    // before, and is what the terminal shows next.
    private fun deletedAtEnd(heldOnlyLine: Boolean) {
        keepLineBefore(ime.text.length)
        committedContext = ime.text
        committedContextConfirmed = heldOnlyLine
    }

    // How many characters the [chars] before the editor's cursor hold, counting any before its
    // start.
    private fun codePointsBeforeCursor(chars: Int): Int {
        val text = ime.text
        val cursor = ime.selectionStart.coerceIn(0, text.length)
        val inEditor = minOf(chars, cursor)
        return Character.codePointCount(text, cursor - inEditor, cursor) + chars - inEditor
    }

    // Cursor moves, kept at the end, and edits away from it.
    // Where the keyboard last asked its cursor to go when [setSelection] kept it at the end
    // instead, or -1.
    private var keptFrom = -1

    override fun setSelection(start: Int, end: Int): Boolean {
        val length = ime.text.length
        // The terminal's cursor stays at the end, so the keyboard's cursor does too: a move away
        // from it (Gboard's
        // space-bar drag) is kept there, and Backspace deletes what the terminal shows before its
        // cursor. A range, the
        // delete gesture's preview, stays the keyboard's.
        val keep = start == end && start != length
        val result = ime.setSelection(if (keep) length else start, if (keep) length else end)
        if (result) {
            if (keep) keptFrom = start.coerceIn(0, length)
            scheduleSelectionUpdate()
        }
        return result
    }

    private fun projectEditableChange(before: String) {
        val after = ime.text
        if (before != after) replaceCommittedContext(before, after)
        // The retype leaves the terminal's cursor at the end, so the keyboard's goes there too
        // (edits only at the end:
        // docs/keyboard.md, "Capabilities"). A range is the keyboard's own.
        if (ime.selectionStart == ime.selectionEnd) ime.select(after.length)
        composingText = composingSpanText()
        committedContext = projectedContext()
        committedContextConfirmed = false
        keepLineBefore(committedContext.length)
        scheduleSelectionUpdate()
    }

    // The keyboard starts afresh mid-input, whose echo the screen may not show yet: its fresh
    // editor waits for the line, as
    // after a shortcut's key, and takes it at the next check rather than hold one the input is
    // still changing.
    private fun restartForLine() {
        output.awaitLine()
        output.restart()
    }

    // The settled line: the keyboard's words checked against the terminal's, and the line taken
    // again.
    /**
     * The output settled with [terminalText] before the terminal's cursor: the keyboard's words are
     * checked against it, and dropped once the cursor has moved on; an editor holding only the line
     * takes its [command] instead. Not after input until the line settles: a change may show the
     * screen before its echo (an earlier input's, say, on a slow link, which may even end with the
     * keyboard's words), so the desktop's checks wait meanwhile, and this one waits again.
     */
    fun validate(
        terminalText: String,
        command: String,
        fromWait: Boolean = false,
        unchanged: Boolean = false,
    ) {
        if (!model.lineSettled) return output.awaitLine()
        if (holdSettledLine(command)) return
        // Over a composition the editor can't take the line: the desktop checks again once it's
        // done.
        if (composingText.isNotEmpty()) checkDeferred = true
        // The composition is on the terminal's line, so its echo, whole or begun, ends the text
        // before the cursor: the
        // committed words are checked against what precedes it.
        val composed = composingText.takeIf { editsAtEnd(composition = true) }.orEmpty()
        val echoed =
            (composed.length downTo 1).firstOrNull {
                terminalText.endsWith(composed.substring(0, it))
            } ?: 0
        val textBeforeCursor = terminalText.dropLast(echoed)
        val lineUnchangedOrMasked =
            unchanged ||
                echoedText?.let { held ->
                    (held.isNotEmpty() || command.isNotEmpty()) && isMaskedEcho(command, held)
                } == true
        // A composition whose characters never echoed at all after the settled wait (pure -echo or
        // masked echo) switches out of full suggestions instead of buffering a password.
        val composedEchoedAsMasks =
            composed.all(::isPasswordMaskChar) &&
                echoedText != null &&
                command.length >= echoedText!!.length + composed.length
        if (fromWait && composed.isNotEmpty() && lineUnchangedOrMasked && !composedEchoedAsMasks) {
            clearEditableContext()
            output.noEcho()
            return
        }
        if (committedContext.isEmpty()) return
        if (textBeforeCursor.endsWith(committedContext)) {
            committedContextConfirmed = true
            echoedText = committedContext
            return takeLineAfterWords(command)
        }
        // Words not yet confirmed may still be echoing on a slow link: kept while part of their
        // echo shows.
        if (!committedContextConfirmed && hasEchoedContextPrefix(textBeforeCursor)) return
        // The screen may show only the line's end, its start out of view (a box scrolled, or read
        // from a row partway): a
        // tail of the editor's text as last echoed, then the words typed since, is their echo, and
        // the editor takes it.
        if (showsEchoedTailThenWords(textBeforeCursor)) return takeLine(editableTail(command))
        if (composingText.isEmpty() || composed.isEmpty()) {
            // A composition away from the end has text after it on the line, so it goes too. When
            // unconfirmed input produced no echo (or only mask chars) across the settled wait,
            // switch to the plain editor rather than looping restarts.
            clearEditableContext()
            if (fromWait && !committedContextConfirmed && lineUnchangedOrMasked) {
                output.noEcho()
            } else {
                restartForLine()
            }
        } else {
            // Input may have started at the cursor's new place before the output settled: the
            // composition stays, without the committed text from before (say `this`, without the
            // tmux selector's `1` from `1this`).
            ime.replace(composingText, composingText.length, composing = true)
            committedContext = ""
            committedContextConfirmed = false
            lineText = null
            echoedText = null
            output.report(composingText.length, composingText.length, 0, composingText.length)
        }
    }

    // The keyboard's words have echoed: after a key cleared the editor (an arrow, say), or a fresh
    // one waited for the
    // line, it held only the words since, and now takes the whole line they end. Not over a
    // composition or the delete
    // gesture's range, nor mid-edit: then once the edit is done.
    private fun takeLineAfterWords(command: String) {
        val line = editableTail(command)
        val text = ime.text
        if (text == line || !line.endsWith(text)) return
        takeLine(line)
    }

    // The editor takes [line], unless over a composition or the delete gesture's range, or
    // mid-edit: then once that's done.
    private fun takeLine(line: String) {
        checkDeferred =
            composingText.isNotEmpty() || ime.selectionStart != ime.selectionEnd || editing
        if (checkDeferred) return
        hold(line)
        scheduleSelectionUpdate()
    }

    // Mid-edit: in a batch, before an Enter's replay, or with a shortcut's modifier held (a retype
    // would be shortcuts).
    private val editing: Boolean
        get() = batchEditDepth > 0 || postEnterSubmittedText != null || output.shortcutModifiers

    // The line has settled since the model awaited it, with [terminalText] before the cursor: an
    // editor holding only the
    // line takes it, and one holding words of its own has them checked, their echo begun (the
    // one-second wait in
    // docs/keyboard.md, "Checking the line").
    fun settledUnchanged(terminalText: String, command: String, unchanged: Boolean) {
        if (holdSettledLine(command) || holdsOnlyLine) return
        if (editing) checkDeferred = true
        else validate(terminalText, command, fromWait = true, unchanged = unchanged)
    }

    // Whether the editor holds only the terminal's line, or nothing (after a key that changed it):
    // then it takes the
    // line's [command] as it now stands.
    fun holdSettledLine(command: String): Boolean {
        if (!holdsOnlyLine) return false
        if (editing) return false.also { checkDeferred = true }
        val line = editableTail(command)
        if (ime.text != line) {
            hold(line)
            scheduleSelectionUpdate()
        }
        return true
    }

    // [line], the terminal's line before its cursor, is the editor's text, with the keyboard's
    // cursor at its end.
    fun hold(line: String) {
        checkDeferred = false
        ime.replace(line)
        composingText = ""
        committedContext = line
        committedContextConfirmed = true
        lineText = line
        echoedText = line
    }

    // The editor is cleared: an interrupted composition mustn't leave lengths a later one would
    // delete by.
    fun reset() {
        ime.clear()
        composingText = ""
        committedContext = ""
        committedContextConfirmed = false
        lineText = null
        echoedText = null
    }

    // Whether [textBeforeCursor] is a tail of the text last echoed (maybe empty), then the words
    // typed since.
    private fun showsEchoedTailThenWords(textBeforeCursor: String): Boolean {
        val held = echoedText ?: return false
        val since = committedContext.removePrefix(held)
        return since.isNotEmpty() &&
            textBeforeCursor.endsWith(since) &&
            held.endsWith(textBeforeCursor.dropLast(since.length))
    }

    // Whether the screen ends with the start of the editor's words' echo: some of the keyboard's
    // words, past the line the
    // editor held, which alone isn't their echo.
    private fun hasEchoedContextPrefix(textBeforeCursor: String): Boolean {
        val held = lineText?.length ?: 0
        return (minOf(textBeforeCursor.length, committedContext.length) downTo held + 1).any {
            textBeforeCursor.endsWith(committedContext.substring(0, it))
        }
    }
}
