package com.tntmux.terminal.api

import android.annotation.SuppressLint
import android.os.Build
import android.text.Editable
import android.text.Selection
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.TextAttribute
import androidx.annotation.RequiresApi
import androidx.compose.ui.input.key.KeyEvent as ComposeKeyEvent
import androidx.core.view.inputmethod.EditorInfoCompat
import com.tntmux.terminal.termlib.MAX_DELETE_SURROUNDING
import com.tntmux.terminal.termlib.TerminalFrameRateBoost
import com.tntmux.terminal.termlib.boundedTerminalText
import com.tntmux.terminal.termlib.termlibConnection
import org.connectbot.terminal.ImeInputView
import org.connectbot.terminal.ImeShortcutInputMode

/*
 * The keyboard behind one hook (docs/keyboard.md, "Where the code lives"). termlib's ImeInputView asks [ImeEditor]
 * for each connection: with Keyboard suggestions, the full editor's is the app's; the plain one is
 * [TerminalKeyboard.PlainConnection] wrapped by [termlibConnection] (TerminalImeView.kt) so multi-line
 * bracketed paste and oversized paste work in plain mode too. The adapter here turns each keyboard call into
 * one call on the app's [KeyboardLine], which decides everything, over the platform's editor, which the
 * keyboard reads as ever.
 */

private val PASSWORD_MASK_CHARS = charArrayOf('*', '\u2022', '\u00b7')

/** Whether [ch] is a common terminal password mask character (`*`, `•`, or `·`). */
fun isPasswordMaskChar(ch: Char): Boolean = ch in PASSWORD_MASK_CHARS

/**
 * Whether [current] equals [baseline] or [baseline] followed solely by password mask characters.
 */
fun isMaskedEcho(current: String, baseline: String): Boolean {
    if (!current.startsWith(baseline)) return false
    for (index in baseline.length until current.length) {
        if (current[index] !in PASSWORD_MASK_CHARS) return false
    }
    return true
}

/**
 * The hook: termlib's editor asks it for each connection, and tells it of its buffer resets and
 * shortcut restarts.
 */
internal interface ImeEditor {
    /** The workspace editor's connection (full or plain), or null to fall back to termlib's own. */
    fun connect(outAttrs: EditorInfo, fullEditor: Boolean): InputConnection?

    /** The editor's text is cleared (a key that bypassed the keyboard, or a new key handler). */
    fun reset()

    /**
     * While the connection's own Backspace reaches the terminal, which the editor mirrors rather
     * than clears.
     */
    val keepsEditable: Boolean

    /** A shortcut's key may change the line: a fresh editor waits for it. */
    fun awaitLine()
}

/**
 * The editor's text as the keyboard edits it: chars, with -1 at both ends for a selection or
 * composition there isn't.
 */
interface KeyboardText {
    val text: String
    val selectionStart: Int
    val selectionEnd: Int
    val compositionStart: Int
    val compositionEnd: Int

    // The platform's edits, as the keyboard asked for them.
    fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean

    fun setComposingRegion(start: Int, end: Int): Boolean

    fun finishComposingText(): Boolean

    fun deleteSurroundingText(before: Int, after: Int): Boolean

    fun setSelection(start: Int, end: Int): Boolean

    /** [text] in place of everything: all of it composed, or none with the cursor at [cursor]. */
    fun replace(text: String, cursor: Int = text.length, composing: Boolean = false)

    fun delete(start: Int, end: Int)

    fun select(cursor: Int)

    fun clear()
}

/** What the model sends the terminal, and asks of the editor around it. */
interface KeyboardOutput {
    /** Plain Backspaces, whatever modifier the extra keys latched. */
    fun backspaces(count: Int)

    /** Text as typed. */
    fun type(text: String)

    /** Text as the keyboard committed it, which a sticky modifier applies to. */
    fun commit(text: String)

    /**
     * Multi-line text as a bracketed paste, after the keys before it; false, sending nothing, when
     * it won't be bracketed.
     */
    fun paste(text: String): Boolean

    /** A Backspace key, through the connection's key path. */
    fun deleteKey(): Boolean

    fun restart()

    /**
     * Typed input did not echo (or echoed only mask characters): switch to the plain editor until
     * the terminal line changes instead of looping restarts.
     */
    fun noEcho() = restart()

    /**
     * Input may change the line (the model's own, a key, a restart): the desktop's checks wait
     * until the line has been unchanged a second, or, on a line that keeps changing, quiet after
     * three seconds. A fresh editor waits for it too.
     */
    fun awaitLine()

    /** Where the keyboard's selection and composition are now. */
    fun report(selectionStart: Int, selectionEnd: Int, compositionStart: Int, compositionEnd: Int)

    /** The text again, to a keyboard monitoring it under [token]. */
    fun pushText(token: Int)

    val shortcutModifiers: Boolean
    val modifierMask: Int

    /** The editor is the shortcut input's ASCII one. */
    val forceAscii: Boolean

    fun finishShortcut(restartWhenStillActive: Boolean)
}

/**
 * A key the keyboard sent: whether it goes down, is Backspace or Enter, has no modifier of its own,
 * and is itself a modifier (Shift), which sends the terminal nothing.
 */
data class KeyboardKey(
    val down: Boolean,
    val delete: Boolean,
    val enter: Boolean,
    val plain: Boolean,
    val modifier: Boolean = false,
)

/** The model of one connection: each keyboard call, and the desktop's checks of the line. */
interface KeyboardLine {
    fun beginBatchEdit(): Boolean

    fun endBatchEdit(): Boolean

    /** A keyboard monitors the text under [token]. */
    fun monitor(token: Int)

    fun setSelection(start: Int, end: Int): Boolean

    fun setComposingRegion(start: Int, end: Int): Boolean

    /** [text] as the keyboard sent it, and as [bounded] text. */
    fun setComposingText(text: CharSequence, bounded: String, newCursorPosition: Int): Boolean

    fun finishComposingText(): Boolean

    fun deleteSurroundingText(before: Int, after: Int): Boolean

    fun deleteSurroundingTextInCodePoints(before: Int, after: Int): Boolean

    /** [key], which [deliver] gives the terminal. */
    fun sendKey(key: KeyboardKey, deliver: () -> Boolean): Boolean

    fun commitText(text: String, newCursorPosition: Int): Boolean

    fun replaceText(start: Int, end: Int, text: String, newCursorPosition: Int): Boolean
}

/**
 * The model across an editor's connections: the line a fresh one holds, and the desktop's checks of
 * the line.
 */
interface KeyboardModel {
    /**
     * What a fresh editor holds, given the line before the terminal's cursor, and whether shortcut
     * modifiers are held.
     */
    fun initialLine(lineBeforeCursor: String, shortcut: Boolean): String

    /**
     * A full editor's connection over [text], holding [line]; null when the editor is a plain one.
     */
    fun connect(text: KeyboardText?, output: KeyboardOutput?, line: String): KeyboardLine?

    fun reset()

    val keepsEditable: Boolean

    fun awaitLine()

    /** Whether the line has settled since [awaitLine]: until then the desktop's checks wait. */
    val lineSettled: Boolean

    /**
     * The line has settled since [awaitLine], with [textBeforeCursor] before the terminal's cursor,
     * [command] its end, and [unchanged] true when the screen stayed unchanged (or mask-only)
     * across the wait.
     */
    fun holdSettledLine(textBeforeCursor: String, command: String, unchanged: Boolean = false)

    /**
     * The output settled with [textBeforeCursor] before the terminal's cursor, [command] its end
     * after any prompt.
     */
    fun validate(textBeforeCursor: String, command: String)

    /**
     * Whether the desktop's checks already reach [line], whose connection the keyboard called; they
     * do from now on.
     */
    fun follow(line: KeyboardLine): Boolean

    /**
     * Whether the editor holds anything of the keyboard's own: words, a composition, or an Enter's
     * replay.
     */
    val holdsText: Boolean

    /**
     * Whether the editor already holds unconfirmed typed or composed text (updated only after each
     * edit sends its keys, so the first character after an idle or modifier call still sees false).
     */
    val hasUnconfirmedText: Boolean
}

/**
 * The adapter: [view]'s connections, through [model], with the desktop's [lineBeforeCursor],
 * [onAwaitLine] and [onPaste].
 */
internal class TerminalKeyboard(
    private val view: ImeInputView,
    private val model: KeyboardModel,
    private val lineBeforeCursor: () -> String,
    private val onAwaitLine: () -> Unit,
    private val onPaste: (String, Boolean) -> Boolean,
    private val onNoEcho: () -> Unit,
) : ImeEditor {
    private var plainConnection: PlainConnection? = null

    override fun connect(outAttrs: EditorInfo, fullEditor: Boolean): InputConnection? {
        plainConnection?.editable?.clear()
        if (!fullEditor) {
            model.connect(null, null, "")
            val plain = PlainConnection().also { plainConnection = it }
            return termlibConnection(
                plain,
                onPaste = { text, requireBracketed ->
                    onPaste(text, requireBracketed).also { pasted ->
                        if (pasted) plain.editable?.clear()
                    }
                },
                shortcutModifiers = view.keyboardHandler::hasTerminalShortcutModifiers,
            )
        }
        plainConnection = null
        val line =
            model.initialLine(
                lineBeforeCursor(),
                view.keyboardHandler.hasTerminalShortcutModifiers(),
            )
        outAttrs.initialSelStart = line.length
        outAttrs.initialSelEnd = line.length
        EditorInfoCompat.setInitialSurroundingText(outAttrs, line)
        return Connection().also { it.editor = model.connect(it.text, it.output, line)!! }
    }

    override fun reset() {
        plainConnection?.editable?.clear()
        model.reset()
    }

    override val keepsEditable: Boolean
        get() = model.keepsEditable

    override fun awaitLine() {
        model.awaitLine()
        onAwaitLine()
    }

    val lineSettled: Boolean
        get() = model.lineSettled

    fun holdSettledLine(textBeforeCursor: String, command: String, unchanged: Boolean = false) =
        model.holdSettledLine(textBeforeCursor, command, unchanged)

    fun validate(textBeforeCursor: String, command: String) =
        model.validate(textBeforeCursor, command)

    val holdsText: Boolean
        get() = model.holdsText

    val hasUnconfirmedText: Boolean
        get() = model.hasUnconfirmedText

    private inner class Connection : BaseInputConnection(view, true) {
        lateinit var editor: KeyboardLine

        // The keyboard calls this editor, so the checks follow it: if they reached another, the
        // line is checked again.
        private val line: KeyboardLine
            get() = editor.also { follow() }

        private fun follow() {
            if (!model.follow(editor)) awaitLine()
        }

        // The platform closes a connection another has replaced: its editor ends its composition,
        // but the checks stay with
        // the new one. (Super adds only setImeConsumesInput(false), the interface's no-op here.)
        @SuppressLint("MissingSuperCall")
        override fun closeConnection() {
            editor.finishComposingText()
        }

        // A full editor's text is never null.
        private val buffer: Editable
            get() = editable!!

        val text =
            object : KeyboardText {
                override val text: String
                    get() = buffer.toString()

                override val selectionStart: Int
                    get() = Selection.getSelectionStart(buffer)

                override val selectionEnd: Int
                    get() = Selection.getSelectionEnd(buffer)

                override val compositionStart: Int
                    get() = BaseInputConnection.getComposingSpanStart(buffer)

                override val compositionEnd: Int
                    get() = BaseInputConnection.getComposingSpanEnd(buffer)

                override fun setComposingText(text: CharSequence, newCursorPosition: Int) =
                    composeText(text, newCursorPosition)

                override fun setComposingRegion(start: Int, end: Int) = composeRegion(start, end)

                override fun finishComposingText() = finishComposing()

                override fun deleteSurroundingText(before: Int, after: Int) =
                    deleteSurrounding(before, after)

                override fun setSelection(start: Int, end: Int) = select(start, end)

                override fun replace(text: String, cursor: Int, composing: Boolean) {
                    buffer.replace(0, buffer.length, text)
                    if (composing) BaseInputConnection.setComposingSpans(buffer)
                    else BaseInputConnection.removeComposingSpans(buffer)
                    Selection.setSelection(buffer, cursor)
                }

                override fun delete(start: Int, end: Int) {
                    buffer.delete(start, end)
                }

                override fun select(cursor: Int) = Selection.setSelection(buffer, cursor)

                override fun clear() = buffer.clear()
            }

        val output =
            object : KeyboardOutput {
                override fun backspaces(count: Int) =
                    repeat(count.coerceAtLeast(0)) { view.keyboardHandler.onImeDeleteBackward() }

                override fun type(text: String) {
                    if (text.isNotEmpty())
                        view.keyboardHandler.onTextInput(text.toByteArray(Charsets.UTF_8))
                }

                override fun commit(text: String) = view.keyboardHandler.onCommittedText(text)

                override fun paste(text: String) = onPaste(text, true)

                override fun deleteKey() =
                    sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))

                override fun restart() = view.onRestartInput(view)

                override fun noEcho() = onNoEcho()

                override fun awaitLine() = this@TerminalKeyboard.awaitLine()

                override fun report(
                    selectionStart: Int,
                    selectionEnd: Int,
                    compositionStart: Int,
                    compositionEnd: Int,
                ) =
                    view.onUpdateSelection(
                        view,
                        selectionStart,
                        selectionEnd,
                        compositionStart,
                        compositionEnd,
                    )

                override fun pushText(token: Int) =
                    view.inputMethodManager.updateExtractedText(view, token, extracted(false))

                override val shortcutModifiers: Boolean
                    get() = view.keyboardHandler.hasTerminalShortcutModifiers()

                override val modifierMask: Int
                    get() = view.keyboardHandler.getModifierMask()

                override val forceAscii: Boolean
                    get() = view.shortcutInputMode == ImeShortcutInputMode.FORCE_ASCII

                override fun finishShortcut(restartWhenStillActive: Boolean) =
                    view.finishShortcutInput(restartWhenStillActive)
            }

        // The platform's edits, for [text].
        private fun composeText(text: CharSequence, newCursorPosition: Int) =
            super.setComposingText(text, newCursorPosition)

        private fun composeRegion(start: Int, end: Int) = super.setComposingRegion(start, end)

        private fun finishComposing() = super.finishComposingText()

        private fun deleteSurrounding(before: Int, after: Int) =
            super.deleteSurroundingText(before, after)

        private fun select(start: Int, end: Int) = super.setSelection(start, end)

        private fun extracted(withStyles: Boolean) =
            ExtractedText().apply {
                text = if (withStyles) buffer.subSequence(0, buffer.length) else buffer.toString()
                startOffset = 0
                partialStartOffset = -1
                partialEndOffset = -1
                selectionStart = Selection.getSelectionStart(buffer).coerceAtLeast(0)
                selectionEnd = Selection.getSelectionEnd(buffer).coerceAtLeast(0)
                flags = if ('\n' in buffer) 0 else ExtractedText.FLAG_SINGLE_LINE
            }

        override fun performContextMenuAction(id: Int): Boolean {
            if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
                // The keyboard's Paste ends the editor's text first, which must be this one's.
                follow()
                val paste = view.onPasteRequest ?: return false
                paste()
                return true
            }
            return super.performContextMenuAction(id)
        }

        // Not followed: the platform's own edits, which the model makes on its editor (a closed
        // one's too), batch as well.
        override fun beginBatchEdit() = editor.beginBatchEdit()

        override fun endBatchEdit() = editor.endBatchEdit()

        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText {
            if (request != null && flags and InputConnection.GET_EXTRACTED_TEXT_MONITOR != 0)
                line.monitor(request.token)
            return extracted(flags and InputConnection.GET_TEXT_WITH_STYLES != 0)
        }

        override fun setSelection(start: Int, end: Int) = line.setSelection(start, end)

        override fun setComposingRegion(start: Int, end: Int) = line.setComposingRegion(start, end)

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            // Typing holds the 120 Hz request.
            TerminalFrameRateBoost.markInteraction()
            val bounded = boundedTerminalText(text) ?: return false
            return line.setComposingText(text ?: "", bounded, newCursorPosition)
        }

        override fun finishComposingText() = line.finishComposingText()

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            TerminalFrameRateBoost.markInteraction()
            return line.deleteSurroundingText(beforeLength, afterLength)
        }

        override fun deleteSurroundingTextInCodePoints(
            beforeLength: Int,
            afterLength: Int,
        ): Boolean {
            TerminalFrameRateBoost.markInteraction()
            return line.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            TerminalFrameRateBoost.markInteraction()
            val key =
                KeyboardKey(
                    event.action == KeyEvent.ACTION_DOWN,
                    event.keyCode == KeyEvent.KEYCODE_DEL,
                    event.keyCode == KeyEvent.KEYCODE_ENTER,
                    event.hasNoModifiers(),
                    KeyEvent.isModifierKey(event.keyCode),
                )
            return line.sendKey(key) { view.dispatchKeyEvent(event) }
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            TerminalFrameRateBoost.markInteraction()
            val bounded = boundedTerminalText(text)
            if (bounded == null) {
                val raw = text?.toString() ?: return false
                val active = line
                active.commitText("", 1)
                if (!onPaste(raw, false)) return false
                val restart = model.holdsText
                view.resetImeBuffer()
                awaitLine()
                if (restart) view.onRestartInput(view)
                return true
            }
            return line.commitText(bounded, newCursorPosition)
        }

        @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        override fun replaceText(
            start: Int,
            end: Int,
            text: CharSequence,
            newCursorPosition: Int,
            textAttribute: TextAttribute?,
        ): Boolean {
            TerminalFrameRateBoost.markInteraction()
            val bounded = boundedTerminalText(text) ?: return false
            return line.replaceText(start, end, bounded, newCursorPosition)
        }
    }

    /**
     * Plain-mode connection (`TYPE_NULL` / no-suggestions) mirroring termlib's non-full-editor
     * `TerminalInputConnection` so [termlibConnection] can attach bracketed and oversized paste
     * handling without patching upstream `ImeInputView`.
     */
    private inner class PlainConnection : BaseInputConnection(view, false) {
        override fun performContextMenuAction(id: Int): Boolean {
            if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
                val paste = view.onPasteRequest ?: return false
                paste()
                return true
            }
            return super.performContextMenuAction(id)
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN) {
                view.keyboardHandler.onKeyEvent(ComposeKeyEvent(event))
                view.finishShortcutInput(restartWhenStillActive = false)
            }
            return true
        }

        override fun deleteSurroundingText(leftLength: Int, rightLength: Int): Boolean {
            if (rightLength == 0 && leftLength == 0) {
                return sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            }
            repeat(leftLength.coerceIn(0, MAX_DELETE_SURROUNDING)) {
                sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            }
            super.deleteSurroundingText(leftLength, rightLength)
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            editable?.clear()
            val committed = text?.toString().orEmpty()
            if (committed.isNotEmpty()) {
                if (view.keyboardHandler.hasTerminalShortcutModifiers()) {
                    view.keyboardHandler.onCommittedText(committed)
                    view.finishShortcutInput(restartWhenStillActive = true)
                } else {
                    view.keyboardHandler.onTextInput(committed.toByteArray(Charsets.UTF_8))
                }
            }
            return true
        }
    }
}
