package com.tntmux.terminal.termlib

import android.os.Build
import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.TextAttribute
import androidx.annotation.RequiresApi
import org.connectbot.terminal.ImeInputView
import org.connectbot.terminal.KeyboardHandler

/*
 * Adapts termlib's ImeInputView to the workspace keyboard. See docs/keyboard.md for the editor
 * and `android/termlib/patches/series` for the upstream hooks.
 */

/** Upper bound on a deletion's lengths: real keyboards send single digits. */
internal const val MAX_DELETE_SURROUNDING = 4096

private const val MAX_TERMINAL_TEXT_BYTES = 4 * 1024
private const val MAX_TERMINAL_TEXT_UTF16 = 4 * 1024

/** Bound raw Android text before normalization or per-codepoint JNI dispatch. */
internal fun boundedTerminalText(text: CharSequence?): String? {
    val candidate = text ?: return ""
    if (candidate.length > MAX_TERMINAL_TEXT_UTF16) return null
    val value = candidate.toString()
    if (value.toByteArray(Charsets.UTF_8).size > MAX_TERMINAL_TEXT_BYTES) return null
    return value
}

/**
 * Retargets [this], a retained view, when its terminal's key handler changes, as the [fullEditor]
 * or the plain one that terminal's program needs: one restart either way, unless [sameTarget] is
 * true (a same-pane emulator reseed) and the editor mode stays the same.
 */
internal fun ImeInputView.updateKeyboardHandler(
    updated: KeyboardHandler,
    fullEditor: Boolean,
    sameTarget: Boolean = false,
) {
    if (keyboardHandler === updated) return
    val modeChanged = isComposeModeActive != fullEditor
    if (sameTarget && !modeChanged) {
        keyboardHandler = updated
        return
    }
    resetImeBuffer()
    keyboardHandler = updated
    if (modeChanged) {
        isComposeModeActive = fullEditor
        TerminalDiagnostics.breadcrumb(
            TerminalBreadcrumb.IME_EDITOR_MODE,
            arg0 = if (fullEditor) 1 else 0,
        )
    } else if (windowToken != null) {
        onRestartInput(this)
    }
}

/**
 * Whether [text] holds both a line break and non-line-break content, matching full-editor paste
 * detection (a bare newline acts as Enter, not a bracketed paste).
 */
internal fun hasMultilineContent(text: String): Boolean {
    var hasBreak = false
    var hasContent = false
    for (ch in text) {
        if (ch == '\n' || ch == '\r') hasBreak = true else hasContent = true
        if (hasBreak && hasContent) return true
    }
    return false
}

/**
 * termlib's own connection (the plain editor's, or the full one without the app's model), with what
 * the app adds: typing holds the 120 Hz request, multi-line text uses bracketed paste when the
 * terminal accepts it, oversized commits (> 4 KiB) route through [onPaste] instead of being dropped
 * silently, and a deletion in characters goes out as termlib's in chars, which sends the terminal
 * Backspaces.
 */
internal fun termlibConnection(
    connection: InputConnection,
    onPaste: ((String, Boolean) -> Boolean)? = null,
    shortcutModifiers: (() -> Boolean)? = null,
): InputConnection =
    object : InputConnectionWrapper(connection, false) {
        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            TerminalFrameRateBoost.markInteraction()
            return super.setComposingText(
                boundedTerminalText(text) ?: return false,
                newCursorPosition,
            )
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            TerminalFrameRateBoost.markInteraction()
            val bounded = boundedTerminalText(text)
            if (bounded == null) {
                val raw = text?.toString() ?: return false
                return onPaste?.invoke(raw, false) == true
            }
            if (
                hasMultilineContent(bounded) &&
                    shortcutModifiers?.invoke() != true &&
                    onPaste?.invoke(bounded, true) == true
            ) {
                return true
            }
            return super.commitText(bounded, newCursorPosition)
        }

        // A keyboard's calls with a text attribute (API 33) come here too: the wrapper would pass
        // them straight to termlib's, whose default drops the attribute for the two-argument
        // `setComposingText` and `commitText` anyway.
        @RequiresApi(Build.VERSION_CODES.TIRAMISU)
        override fun setComposingText(
            text: CharSequence,
            newCursorPosition: Int,
            textAttribute: TextAttribute?,
        ): Boolean = setComposingText(text, newCursorPosition)

        @RequiresApi(Build.VERSION_CODES.TIRAMISU)
        override fun commitText(
            text: CharSequence,
            newCursorPosition: Int,
            textAttribute: TextAttribute?,
        ): Boolean = commitText(text, newCursorPosition)

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            TerminalFrameRateBoost.markInteraction()
            return super.deleteSurroundingText(beforeLength, afterLength)
        }

        // The plain editor holds at most a composition, from its start, which the deletion leaves
        // alone: so each character
        // around it is the terminal's, one char each. (Upstream's full editor, only without the
        // app's model, would count a
        // surrogate pair in its own text as two.) A negative length, or nothing, deletes nothing,
        // as the platform's.
        override fun deleteSurroundingTextInCodePoints(
            beforeLength: Int,
            afterLength: Int,
        ): Boolean {
            if (beforeLength < 0 || afterLength < 0 || beforeLength == 0 && afterLength == 0)
                return true
            return deleteSurroundingText(
                beforeLength.coerceAtMost(MAX_DELETE_SURROUNDING),
                afterLength.coerceAtMost(MAX_DELETE_SURROUNDING),
            )
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            TerminalFrameRateBoost.markInteraction()
            return super.sendKeyEvent(event)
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
            return super.replaceText(start, end, text, newCursorPosition, textAttribute)
        }
    }
