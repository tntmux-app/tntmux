package com.tntmux.terminal.input

import com.tntmux.core.input.bound
import com.tntmux.core.testing.FakeImeEditor
import com.tntmux.terminal.api.KeyboardKey
import com.tntmux.terminal.api.KeyboardLine
import com.tntmux.terminal.api.KeyboardOutput
import com.tntmux.terminal.api.isMaskedEcho
import com.tntmux.terminal.api.isPasswordMaskChar
import java.text.Normalizer

/*
 * The keyboard model as the desktop runs it (docs/keyboard.md, "Model tiers"), for its model-tier tests: its editor's
 * connections over a stand-in for the platform's editor, their bytes reaching a program behind the terminal as termlib's
 * key handler sends them, keys through the terminal's key path, restarts, the sticky modifiers' shortcut mode, and the
 * desktop's watch of the line. After every step it checks the invariants in the "Invariants" section of
 * `docs/keyboard.md`.
 */

/** One thing the keyboard, the user, or the terminal does. */
sealed interface KeyboardStep {
    // The keyboard's calls.
    data class Commit(val text: String, val cursor: Int = 1) : KeyboardStep

    data class Compose(val text: String, val cursor: Int = 1) : KeyboardStep

    data class Region(val start: Int, val end: Int) : KeyboardStep

    data class Replace(val start: Int, val end: Int, val text: String) : KeyboardStep

    data object Finish : KeyboardStep

    data class Delete(val before: Int, val after: Int) : KeyboardStep

    data class DeletePoints(val before: Int, val after: Int) : KeyboardStep

    data class Select(val start: Int, val end: Int) : KeyboardStep

    data object BeginBatch : KeyboardStep

    data object EndBatch : KeyboardStep

    /**
     * A key the keyboard sends through the connection (Gboard's Backspace and Enter, a Shift on its
     * own).
     */
    data class Key(val key: KeyName, val down: Boolean = true) : KeyboardStep

    data object Monitor : KeyboardStep

    /** The keyboard, or the platform, starts input again: a new connection. */
    data object Restart : KeyboardStep

    // The user and the terminal.
    /**
     * A hardware key or an extra key: [bytes] reach the terminal past the keyboard, which ends its
     * composition.
     */
    data class Bypass(val bytes: String) : KeyboardStep

    /**
     * A sticky Ctrl from the extra keys: the editor becomes the shortcut mode's, a plain one, as
     * the desktop asks; tapped again before its key, the full editor once more.
     */
    data object Sticky : KeyboardStep

    /** The output settles, and the desktop's watch takes the line. */
    data object Settle : KeyboardStep

    /**
     * The output settles after input, on a line that kept changing past the watch's limit: the
     * watch takes it anyway.
     */
    data object SettleAfterLimit : KeyboardStep

    /** A slow link's echo arrives. */
    data object CatchUp : KeyboardStep

    data class Noise(val text: String) : KeyboardStep

    /**
     * The program asks for bracketed pastes, or stops (bash does at its prompt, and not while a
     * command runs).
     */
    data class PasteMode(val bracketed: Boolean) : KeyboardStep
}

enum class KeyName(
    val bytes: String,
    val delete: Boolean = false,
    val enter: Boolean = false,
    val modifier: Boolean = false,
) {
    DEL("\u007f", delete = true),
    ENTER("\r", enter = true),
    LETTER("q"),
    // As Gboard sends it: down with no meta state of its own.
    SHIFT("", modifier = true),
}

/** An invariant that failed, at [step] (its index), with what was seen. */
class KeyboardViolation(val invariant: String, val step: Int, message: String) :
    AssertionError("$invariant at step $step: $message")

/**
 * The model over [program], holding [program]'s line as a fresh editor does. With [strict], the
 * program shows its line at once and takes every key as text, so the editor's text must always be
 * what the screen shows before the cursor.
 */
class KeyboardSimulation(
    val program: KeyboardProgram,
    private val strict: Boolean =
        ((program as? WrappedScreen)?.program ?: program).let {
            it is ReadlineProgram &&
                it !is ModalProgram &&
                it !is NoEchoProgram &&
                it !is MaskedEchoProgram
        },
) {
    val model = TerminalKeyboardModel()

    // The slow link, the noisy screen and the wrapped line, in any order.
    private val layers =
        generateSequence(program) {
                (it as? NoisyScreen)?.program
                    ?: (it as? SlowEcho)?.program
                    ?: (it as? WrappedScreen)?.program
            }
            .toList()
    private val slow = layers.filterIsInstance<SlowEcho>().firstOrNull()
    private val noisy = layers.filterIsInstance<NoisyScreen>().firstOrNull()
    private val wrapped = layers.any { it is WrappedScreen }
    var editor = FakeImeEditor()
        private set

    private var keyboard: KeyboardLine? = null

    /** What the keyboard last heard: selection start and end, then composition start and end. */
    var told = listOf(0, 0, -1, -1)
        private set

    val sent = StringBuilder()
    private val stepSent = StringBuilder()
    private var callText = ""
    private val stepTyped = mutableListOf<String>()
    private var restartAsked = false

    /**
     * How many times the model has restarted the keyboard: a gesture under way would be dropped
     * (docs/program-reference.md, "Enter timing and wrapped input").
     */
    var restarts = 0
        private set

    /** How many times the model transitioned into dynamic no-echo plain mode. */
    var noEchoTransitions = 0
        private set

    // The desktop's watch: armed by input that may change the line ([awaitLine]), it checks after a
    // second unchanged, or,
    // on a line that kept changing, past its limit; else after each change. The screen it last saw,
    // and whether it has
    // changed since the watch was armed or last checked.
    private var awaitingLine = false
    private var watchedScreen = program.screenBeforeCursor
    private var changedSinceCheck = false

    // The screen before this step's first write: input's echo comes after the call that sent it.
    private var screenBeforeWrites: String? = null

    // How many characters the step's deletion asked for: the user's own deletion may reach past the
    // editor's start (it may
    // not hold the whole line), as their Backspaces would.
    private var deletionAsked = 0
    private var batchDepth = 0
    private var steps = 0

    // Once a combining mark or a variation selector has been sent, the terminal may hold fewer
    // characters than the editor
    // (termlib composes committed text to NFC; docs/keyboard.md, "Limits"): the checks that count
    // them stand aside.
    private var marked = false

    // Until the editor and the line hold none again (a fresh connection or a cleared editor).
    private fun unmark() {
        if (!hasMark(editor.text) && !hasMark(program.line)) marked = false
    }

    // The sticky modifier and the shortcut mode it puts the editor in, plus dynamic no-echo anchor
    // for password-prompt programs (modal editors stay on the full model so Invariant 4 still
    // runs).
    private var sticky = false
    private var shortcutMode: Boolean? = null
    private var noEchoAnchor: String? = null
    private val supportsNoEcho = layers.any { it is NoEchoProgram || it is MaskedEchoProgram }
    private val plain: Boolean
        get() = shortcutMode == false || noEchoAnchor != null

    private val output =
        object : KeyboardOutput {
            override fun backspaces(count: Int) {
                if (count <= 0) return
                if (deletes(program) && !marked) {
                    // Invariant 2: a projection never deletes what precedes the line's input.
                    val before = program.line.substring(0, program.cursor)
                    val available = before.codePointCount(0, before.length)
                    check(
                        count <= maxOf(available, deletionAsked),
                        "2 nothing before the input start",
                    ) {
                        "$count Backspaces with $available characters before the cursor"
                    }
                }
                terminal("\u007f".repeat(count))
            }

            // termlib's key handler sends typed and committed text alike with a sticky modifier,
            // composed to NFC.
            override fun type(text: String) {
                stepTyped += text
                composes(text)
                terminal(nfc(text), shortcut = true)
            }

            override fun commit(text: String) {
                stepTyped += text
                composes(text)
                terminal(nfc(text).replace("\r\n", "\r").replace('\n', '\r'), shortcut = true)
            }

            // The app's paste, when the program takes a bracketed one: the text as it is, between
            // the markers.
            override fun paste(text: String): Boolean {
                if (!program.bracketedPaste) return false
                stepTyped += text
                terminal(ReadlineProgram.PASTE_BEGIN + text + ReadlineProgram.PASTE_END)
                return true
            }

            override fun deleteKey(): Boolean = sendKey(KeyName.DEL, down = true)

            // The desktop's watch, armed: the line as it is once it settles, or after a second
            // unchanged.
            override fun awaitLine() = this@KeyboardSimulation.awaitLine()

            override fun restart() {
                restarts++
                restartAsked = true
            }

            override fun noEcho() {
                if (!supportsNoEcho) {
                    restart()
                    return
                }
                noEchoTransitions++
                noEchoAnchor = program.screenBeforeCursor.trimEnd(::isPasswordMaskChar)
                restartAsked = true
            }

            override fun report(
                selectionStart: Int,
                selectionEnd: Int,
                compositionStart: Int,
                compositionEnd: Int,
            ) {
                told = listOf(selectionStart, selectionEnd, compositionStart, compositionEnd)
            }

            override fun pushText(token: Int) {}

            override val shortcutModifiers: Boolean
                get() = sticky

            override val modifierMask: Int
                get() = if (sticky) CTRL else 0

            override val forceAscii: Boolean
                get() = false

            override fun finishShortcut(restartWhenStillActive: Boolean) =
                finishShortcutInput(restartWhenStillActive)
        }

    init {
        connect()
    }

    /** Runs [step], then checks the invariants. */
    fun run(step: KeyboardStep) {
        steps++
        stepSent.setLength(0)
        screenBeforeWrites = null
        stepTyped.clear()
        val editorBefore = editor.text
        val collapsedBefore = editor.selectionStart == editor.selectionEnd
        val atEndBefore =
            editor.selectionStart == editor.text.length && editor.selectionEnd == editor.text.length
        val composition =
            if (editor.compositionStart >= 0)
                editor.text.substring(editor.compositionStart, editor.compositionEnd)
            else ""
        val compositionAtEnd =
            editor.compositionStart >= 0 && editor.compositionEnd == editor.text.length
        val stickyBefore = sticky
        val line = keyboard
        callText =
            when (step) {
                is KeyboardStep.Commit -> step.text
                is KeyboardStep.Compose -> step.text
                is KeyboardStep.Replace -> step.text
                else -> ""
            }
        deletionAsked =
            when (step) {
                is KeyboardStep.Delete -> step.before
                is KeyboardStep.DeletePoints -> step.before
                else -> 0
            }
        when (step) {
            is KeyboardStep.Commit ->
                if (plain) plainCommit(step.text) else line?.commitText(step.text, step.cursor)
            is KeyboardStep.Compose ->
                if (!plain) line?.setComposingText(step.text, step.text, step.cursor)
            is KeyboardStep.Region -> line?.setComposingRegion(step.start, step.end)
            is KeyboardStep.Replace -> line?.replaceText(step.start, step.end, step.text, 1)
            KeyboardStep.Finish -> line?.finishComposingText()
            is KeyboardStep.Delete ->
                if (plain) plainDelete(step.before)
                else line?.deleteSurroundingText(step.before, step.after)
            is KeyboardStep.DeletePoints ->
                line?.deleteSurroundingTextInCodePoints(step.before, step.after)
            is KeyboardStep.Select -> line?.setSelection(step.start, step.end)
            KeyboardStep.BeginBatch -> {
                batchDepth++
                line?.beginBatchEdit()
            }
            KeyboardStep.EndBatch ->
                if (batchDepth > 0) {
                    batchDepth--
                    line?.endBatchEdit()
                }
            is KeyboardStep.Key ->
                if (plain) rawKey(step.key, step.down)
                else if (line == null) rawKey(step.key, step.down) else sendKey(step.key, step.down)
            KeyboardStep.Monitor -> line?.monitor(1)
            KeyboardStep.Restart -> restartAsked = true
            is KeyboardStep.Bypass -> bypass(step.bytes)
            KeyboardStep.Sticky -> stickyModifier()
            KeyboardStep.Settle -> settle()
            KeyboardStep.SettleAfterLimit -> settle(afterLimit = true)
            KeyboardStep.CatchUp -> slow?.catchUp()
            is KeyboardStep.Noise -> noisy?.noise(step.text)
            is KeyboardStep.PasteMode -> program.bracketedPaste = step.bracketed
        }
        watch()
        if (restartAsked) {
            restartAsked = false
            connect()
        }
        val stepText = callText

        // Invariant 1: a plain Backspace sends exactly one Backspace while the keyboard's cursor is
        // collapsed.
        val backspaceKey =
            step == KeyboardStep.Key(KeyName.DEL) || step == KeyboardStep.Delete(0, 0)
        if (backspaceKey && !stickyBefore && collapsedBefore) {
            check(stepSent.toString() == "\u007f", "1 Backspace never dies") {
                "a Backspace sent ${escaped(stepSent)}"
            }
        }
        // Invariant 6: committing the composition as it is sends nothing.
        if (
            step is KeyboardStep.Commit &&
                step.cursor == 1 &&
                !stickyBefore &&
                compositionAtEnd &&
                step.text == composition &&
                atEndBefore
        ) {
            check(stepSent.isEmpty(), "6 confirming changes nothing") {
                "committing ${escaped(composition)} as composed sent ${escaped(stepSent)}"
            }
        }
        // Invariant 5: every char typed comes from the keyboard's call or its editor (a retype is
        // the call's text and the
        // editor's rest; half of a pair the keyboard sent half of is its own).
        val sources = (stepText + editorBefore + editor.text).toSet()
        for (typed in stepTyped) {
            check(typed.all { it in sources }, "5 nothing is invented") {
                "typed ${escaped(typed)} from ${escaped(stepText)}, the editor ${escaped(editorBefore)} then ${escaped(editor.text)}"
            }
        }
        // Invariant 7: a call sends at most its own size (its text, or the characters it deletes)
        // and a retype of the
        // editor.
        val bound =
            4 * (stepText.length + editorBefore.length + editor.text.length) + deletionAsked + 8
        check(stepSent.length <= bound, "7 bounded") {
            "${stepSent.length} chars sent for ${escaped(stepText)} over ${editorBefore.length}"
        }
        // Invariant 8: a key with a sticky modifier isn't mirrored into the editor.
        if (step is KeyboardStep.Key && step.down && stickyBefore && !plain) {
            check(editor.text.isEmpty(), "8 modifiers stay out") {
                "the editor kept ${escaped(editor.text)} after a modified key"
            }
        }
        if (batchDepth == 0 && keyboard != null) {
            // Invariant 3: the keyboard's cursor is where it was told, and a collapsed one is at
            // the end (the terminal's
            // cursor).
            val actual =
                listOf(
                    editor.selectionStart,
                    editor.selectionEnd,
                    editor.compositionStart,
                    editor.compositionEnd,
                )
            check(told.take(2) == actual.take(2), "3 the keyboard's cursor") {
                "told ${told.take(2)}, the editor's is ${actual.take(2)}"
            }
            if (editor.selectionStart == editor.selectionEnd) {
                check(editor.selectionStart == editor.text.length, "3 the keyboard's cursor") {
                    "the keyboard's cursor at ${editor.selectionStart} in ${escaped(editor.text)}, the terminal's at its end"
                }
            }
            // Invariant 4, strictly: the editor holds what the screen shows before the cursor, up
            // to the keyboard's
            // words.
            if (strict && !marked && !plain) {
                val shown = program.line.substring(0, program.cursor)
                check(
                    shown.endsWith(editor.text) || nfc(shown).endsWith(nfc(editor.text)),
                    "4 it converges",
                ) {
                    "the editor holds ${escaped(editor.text)}, the screen ${escaped(shown)}"
                }
            }
        }
        val caughtUp = slow?.caughtUp != false
        val gesture = editor.selectionStart != editor.selectionEnd
        if (
            step == KeyboardStep.Settle &&
                caughtUp &&
                !marked &&
                !awaitingLine &&
                !plain &&
                keyboard != null &&
                editor.compositionStart < 0 &&
                batchDepth == 0 &&
                !gesture
        ) {
            // Invariant 4: once the output settles, the editor's text is the input on screen, or
            // nothing (not mid-gesture:
            // the delete gesture's range is the keyboard's until it lifts).
            val line = program.command(program.screenBeforeCursor)
            val command = editableTail(line)
            val whole =
                editor.text == command ||
                    nfc(editor.text) == nfc(command) ||
                    acrossWrap(command) ||
                    holdsTypedInput()
            // Or the line's end: a line longer than the editor keeps leaves it a shorter end after
            // a deletion.
            val end = line.length > command.length && command.endsWith(editor.text)
            check(editor.text.isEmpty() || whole || end, "4 it converges") {
                "settled with the editor ${escaped(editor.text)}, the screen's command ${escaped(command)}"
            }
        }
    }

    fun runAll(steps: List<KeyboardStep>) = steps.forEach(::run)

    /**
     * Invariant 4, once all has settled with no gesture or modifier held: the editor holds the
     * line's input, all of it.
     */
    fun checkSettledLine() {
        if (marked || plain || keyboard == null || slow?.caughtUp == false) return
        val line = program.command(program.screenBeforeCursor)
        val command = editableTail(line)
        // A composition stays as the keyboard made it, past the editor's bound too: the editor ends
        // the line.
        val composed = editor.compositionStart >= 0 && line.endsWith(editor.text)
        check(
            editor.text == command ||
                nfc(editor.text) == nfc(command) ||
                composed ||
                acrossWrap(command) ||
                holdsTypedInput(),
            "4 it converges",
        ) {
            "settled with the editor ${escaped(editor.text)}, the screen's command ${escaped(command)}"
        }
    }

    // A box that draws the same rows for more than one input shows each
    // (docs/program-reference.md, "Limits"), its plugin reading the first that draws them, and a
    // blank row in an InputBox falls back to Generic (the cursor's row alone): an editor holding
    // the end of the line as typed, back past where the two part, holds an input on screen.
    private fun holdsTypedInput(): Boolean =
        (program as? FramedScreen)?.showsToo(
            editor.text,
            composing = composing,
            unconfirmed = model.hasUnconfirmedText,
        ) == true

    // A wrapped line's command is only the cursor's row, and the keyboard's words since may reach
    // back past it: the editor
    // holds more than the row, all of it the line's input before the cursor.
    private fun acrossWrap(command: String): Boolean =
        wrapped &&
            editor.text.length > command.length &&
            desktopCommand(program.screenBeforeCursor).endsWith(editor.text)

    /** The keyboard's cursor and composition, as the generator picks positions from them. */
    val editorText: String
        get() = editor.text

    val composing: Boolean
        get() = editor.compositionStart >= 0

    val inShortcutMode: Boolean
        get() = shortcutMode != null

    private fun connect() {
        if (plain) {
            model.connect(null, null, "")
            keyboard = null
            return
        }
        editor = FakeImeEditor()
        batchDepth = 0
        val line = model.initialLine(program.command(program.screenBeforeCursor), shortcut = sticky)
        told = listOf(line.length, line.length, -1, -1)
        keyboard = model.connect(editor, output, line)
        unmark()
    }

    // The connection's key: the model may keep the editor, and the terminal's key path takes it
    // ([rawKey]).
    private fun sendKey(key: KeyName, down: Boolean): Boolean =
        keyboard?.sendKey(KeyboardKey(down, key.delete, key.enter, plain = true, key.modifier)) {
            rawKey(key, down)
        } ?: rawKey(key, down)

    // termlib's view's raw key path (handleRawKeyEvent): unless the editor keeps it, its text goes;
    // then the terminal.
    private fun rawKey(key: KeyName, down: Boolean): Boolean {
        if (down && !model.keepsEditable) resetEditor()
        if (!down) return true
        val modified = sticky && key.bytes.isNotEmpty()
        terminal(if (modified) control(key.bytes) else key.bytes)
        if (modified) sticky = false
        if (key.bytes.isNotEmpty()) finishShortcutInput(restartWhenStillActive = false)
        return true
    }

    // termlib's view's resetImeBuffer.
    private fun resetEditor() {
        model.reset()
        told = listOf(0, 0, -1, -1)
        unmark()
    }

    // The desktop's endComposition, around input past the keyboard.
    private fun bypass(bytes: String) {
        terminal(bytes)
        // A key past the keyboard uses up the sticky modifier, as the key row's do.
        if (sticky && bytes.isNotEmpty()) {
            sticky = false
            if (shortcutMode != null) finishShortcutInput(restartWhenStillActive = false)
        }
        if (plain) return
        val restart = model.holdsText
        resetEditor()
        awaitLine()
        if (restart) restartAsked = true
    }

    // The extra keys' sticky Ctrl, and the desktop's syncShortcutInput: the editor restarts as the
    // shortcut mode's, a plain
    // one (TYPE_NULL), and, the Ctrl let go before its key, as the full editor again, with no input
    // to wait for.
    private fun stickyModifier() {
        sticky = !sticky
        if (sticky) resetEditor()
        shortcutMode = if (sticky) false else null
        restartAsked = true
    }

    // termlib's view's finishShortcutInput, once the modifier's key has gone.
    private fun finishShortcutInput(restartWhenStillActive: Boolean) {
        if (shortcutMode == null) {
            if (restartWhenStillActive) {
                awaitLine()
                restartAsked = true
            }
            return
        }
        val changed = !sticky
        if (changed) shortcutMode = null
        if (changed || restartWhenStillActive) {
            awaitLine()
            restartAsked = true
        }
    }

    private fun awaitLine() {
        model.awaitLine()
        awaitingLine = true
        watchedScreen = screenBeforeWrites ?: program.screenBeforeCursor
        changedSinceCheck = false
    }

    // The watch sees the screen as it now is.
    private fun watch() {
        val screen = program.screenBeforeCursor
        val anchor = noEchoAnchor
        if (anchor != null && !isMaskedEcho(screen, anchor)) {
            noEchoAnchor = null
            restartAsked = true
        }
        if (screen != watchedScreen) changedSinceCheck = true
        watchedScreen = screen
    }

    // The plain editor's commit (termlib's own connection): straight to the terminal, a shortcut's
    // included.
    private fun plainCommit(text: String) {
        if (text.isEmpty()) return
        terminal(if (sticky) control(text) else nfc(text))
        if (sticky) {
            sticky = false
            finishShortcutInput(restartWhenStillActive = true)
        }
    }

    // Its delete: a Backspace key each, through the key handler, as termlib's plain connection
    // sends them, the first with
    // the sticky modifier, which it spends.
    private fun plainDelete(before: Int) {
        terminal("\u007f", shortcut = true)
        terminal("\u007f".repeat(before.coerceIn(1, 4096) - 1))
        finishShortcutInput(restartWhenStillActive = false)
    }

    // The output settles, and the desktop's watch checks: once armed, after a second unchanged, by
    // when the newest echo
    // has begun, or, [afterLimit], at a quiet moment past the watch's limit (the screen changing
    // meanwhile, perhaps an
    // earlier input's echo, holds it off until then); else after a change.
    private fun settle(afterLimit: Boolean = false) {
        slow?.settle(armed = awaitingLine)
        if (afterLimit && awaitingLine) slow?.begin()
        watch()
        val armed = awaitingLine
        val changed = changedSinceCheck
        changedSinceCheck = false
        if (armed && changed && !afterLimit || !armed && !changed) return
        awaitingLine = false
        val screen = program.screenBeforeCursor
        // `it read ""` occurs for both a `Generic` fallback (no box read) and an empty line before
        // the cursor (`Line("")`); trace the reader before classifying a failure.
        check((program as? FramedScreen)?.misread == null, "its plugin reads the box") {
            "it read ${escaped(screen)}, the box shows ${escaped(program.shownBeforeCursor)} of the line ${escaped(program.line)}"
        }
        // (Words of the keyboard's own: an editor holding only the line follows it.)
        val before =
            editor.text
                .takeIf { keyboard != null && !marked && !plain && model.holdsText }
                .orEmpty()
        if (armed) {
            model.holdSettledLine(
                screen,
                program.command(screen),
                unchanged = supportsNoEcho && !changed,
            )
        } else {
            model.validate(screen, program.command(screen))
        }
        // Invariant 4: a check drops the keyboard's words only once the line has moved on from
        // them, never while it still
        // ends with them and their echo has merely yet to show; as far as the screen can show the
        // line.
        val line = program.shownBeforeCursor
        check(
            before.isEmpty() || !line.endsWith(before) || editor.text.endsWith(before),
            "4 it converges",
        ) {
            "a check dropped ${escaped(before)} from the editor, the line ${escaped(line)}, the screen ${escaped(screen)}"
        }
    }

    // Text that NFC changes holds fewer characters on the terminal than in the editor.
    private fun composes(text: String) {
        if (nfc(text) != text) marked = true
    }

    // A combining mark, a variation selector, a lone surrogate, or text that NFC changes.
    private fun hasMark(text: String) =
        nfc(text) != text ||
            text.indices.any { i ->
                val c = text[i]
                Character.getType(c) == Character.NON_SPACING_MARK.toInt() ||
                    Character.getType(c) == Character.ENCLOSING_MARK.toInt() ||
                    c in '\uFE00'..'\uFE0F' ||
                    Character.isSurrogate(c) && !text.isValidUtf16At(i)
            }

    private fun terminal(text: String, shortcut: Boolean = false) {
        if (text.isEmpty()) return
        if (hasMark(text)) marked = true
        val bytes = if (shortcut && sticky) control(text).also { sticky = false } else text
        sent.append(bytes)
        stepSent.append(bytes)
        if (screenBeforeWrites == null) screenBeforeWrites = program.screenBeforeCursor
        program.receive(bytes.encodeToByteArray())
        watch()
    }

    private inline fun check(condition: Boolean, invariant: String, message: () -> String) {
        if (!condition) throw KeyboardViolation(invariant, steps, message())
    }

    companion object {
        private const val CTRL = 4

        // Whether a Backspace deletes in [program] now: not where it is a motion (a modal editor's
        // normal mode).
        private fun deletes(program: KeyboardProgram): Boolean =
            when (program) {
                is SlowEcho -> deletes(program.program)
                is NoisyScreen -> deletes(program.program)
                is WrappedScreen -> deletes(program.program)
                is ModalProgram -> program.inserting
                else -> true
            }

        fun nfc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)

        // A character with Ctrl, as the terminal's key handler sends it: its control code, else
        // itself.
        fun control(text: String): String =
            text
                .map { c ->
                    if (c.lowercaseChar() in 'a'..'z') (c.lowercaseChar() - 'a' + 1).toChar() else c
                }
                .joinToString("")

        fun escaped(text: CharSequence): String = buildString {
            append('"')
            for (c in text) {
                when {
                    c == '\u007f' -> append("⌫")
                    c == '\r' -> append("⏎")
                    c == '"' -> append("\\\"")
                    c < ' ' -> append("^").append((c + 64))
                    c.code > 0x7e -> append("\\u%04x".format(c.code))
                    else -> append(c)
                }
            }
            append('"')
        }
    }
}

// Whether [this] holds a whole surrogate pair at [index], or a char that isn't a surrogate.
private fun String.isValidUtf16At(index: Int): Boolean {
    val c = this[index]
    return when {
        Character.isHighSurrogate(c) ->
            index + 1 < length && Character.isLowSurrogate(this[index + 1])
        Character.isLowSurrogate(c) -> index > 0 && Character.isHighSurrogate(this[index - 1])
        else -> true
    }
}
