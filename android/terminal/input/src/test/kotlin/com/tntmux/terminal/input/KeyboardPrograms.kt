package com.tntmux.terminal.input

import com.tntmux.core.testing.TextScreen
import com.tntmux.core.testing.cellsOf
import com.tntmux.core.testing.wide
import com.tntmux.programs.Agy
import com.tntmux.programs.ClaudeCode
import com.tntmux.programs.Codex
import com.tntmux.programs.CopilotCli
import com.tntmux.programs.Emacs
import com.tntmux.programs.GeminiCli
import com.tntmux.programs.InputBox
import com.tntmux.programs.MAX_BOX_ROWS
import com.tntmux.programs.Nano
import com.tntmux.programs.ProgramPlugin
import com.tntmux.programs.Vim
import com.tntmux.programs.WholeWords
import com.tntmux.terminal.api.ProgramInput

/*
 * The programs behind the terminal that the keyboard model's tests type into (docs/keyboard.md, "Model tiers"): what the
 * keyboard's bytes do to a line, and what the screen then shows before the cursor, as the desktop's watch takes it.
 */

/** A program reading the terminal's input, and the cursor's line as the screen shows it. */
interface KeyboardProgram {
    fun receive(bytes: ByteArray)

    /** The cursor's line before the cursor, prompt and all, as the screen shows it now. */
    val screenBeforeCursor: String

    /** The program's own line: what it would run on Enter, and its cursor in it (chars). */
    val line: String
    val cursor: Int

    /** The program's lines so far, the oldest first, Enter each. */
    val submitted: List<String>

    /**
     * Whether it takes bracketed pastes (bash does at its prompt, and not while a command runs): a
     * paste's lines are its text.
     */
    var bracketedPaste: Boolean

    /**
     * The command the desktop's watch takes from [screen], without OSC 133's marks: after the
     * prompt's marker.
     */
    fun command(screen: String): String = desktopCommand(screen)

    /**
     * The line before the cursor as the screen can show it: all of it, unless the screen loses some
     * ([FramedScreen]'s).
     */
    val shownBeforeCursor: String
        get() = line.substring(0, cursor)
}

/**
 * A readline-like line editor behind [prompt]: text goes in at the cursor, Backspace deletes the
 * character before it, the arrows move it, Ctrl-A/E go to the ends, Ctrl-U and Ctrl-W delete back
 * to the start or a word, Ctrl-C drops the line, Up recalls the last line, and Enter submits it. A
 * bracketed paste goes in at the cursor, line breaks and all, as readline's multi-line line, whose
 * last row the screen's cursor row shows. The screen shows it at once.
 */
open class ReadlineProgram(
    private val prompt: String = "$ ",
    initial: String = "",
    override var bracketedPaste: Boolean = false,
) : KeyboardProgram {
    private val text = StringBuilder(initial)
    override var cursor = initial.length
        protected set

    override val submitted = mutableListOf<String>()
    private val pending = StringBuilder()

    override val line: String
        get() = text.toString()

    override val screenBeforeCursor: String
        get() = (prompt + text.substring(0, cursor)).substringAfterLast('\n')

    override fun receive(bytes: ByteArray) {
        val input = pending.append(bytes.decodeToString()).toString()
        pending.setLength(0)
        var at = 0
        while (at < input.length) {
            val used = key(input, at)
            if (used == 0) {
                // An escape sequence cut off by the end of this write: the rest comes with the
                // next.
                pending.append(input, at, input.length)
                return
            }
            at += used
        }
    }

    /**
     * Takes the key at [at] in [input], and returns how many chars it was, or 0 for an unfinished
     * escape sequence.
     */
    protected open fun key(input: String, at: Int): Int {
        val c = input[at]
        when {
            bracketedPaste && input.startsWith(PASTE_BEGIN, at) -> {
                val end = input.indexOf(PASTE_END, at)
                if (end < 0) return 0
                text.insert(cursor, input, at + PASTE_BEGIN.length, end)
                cursor += end - at - PASTE_BEGIN.length
                return end + PASTE_END.length - at
            }
            c == '\u001b' -> {
                if (at + 2 >= input.length) return 0
                if (input[at + 1] != '[' && input[at + 1] != 'O') return 2
                when (input[at + 2]) {
                    'D' -> left()
                    'C' -> right()
                    'A' -> submitted.lastOrNull()?.let { replaceLine(it) }
                    'B' -> replaceLine("")
                }
                return 3
            }
            c == '\u007f' || c == '\b' -> backspace()
            c == '\r' || c == '\n' -> {
                submitted += line
                replaceLine("")
            }
            c == '\u0001' -> cursor = 0
            c == '\u0005' -> cursor = text.length
            c == '\u0015' -> {
                text.delete(0, cursor)
                cursor = 0
            }
            c == '\u0017' -> {
                var from = cursor
                while (from > 0 && text[from - 1] == ' ') from--
                while (from > 0 && text[from - 1] != ' ') from--
                text.delete(from, cursor)
                cursor = from
            }
            c == '\u0003' -> replaceLine("")
            c < ' ' -> {}
            else -> {
                val count = Character.charCount(input.codePointAt(at))
                text.insert(cursor, input, at, at + count)
                cursor += count
                return count
            }
        }
        return 1
    }

    protected fun backspace() {
        if (cursor == 0) return
        val count = Character.charCount(text.codePointBefore(cursor))
        text.delete(cursor - count, cursor)
        cursor -= count
    }

    protected fun left() {
        if (cursor > 0) cursor -= Character.charCount(text.codePointBefore(cursor))
    }

    private fun right() {
        if (cursor < text.length) cursor += Character.charCount(text.codePointAt(cursor))
    }

    private fun replaceLine(new: String) {
        text.replace(0, text.length, new)
        cursor = text.length
    }

    companion object {
        const val PASTE_BEGIN = "\u001b[200~"
        const val PASTE_END = "\u001b[201~"
    }
}

/**
 * A modal line editor, as vi's mode in a shell: in insert mode, as [ReadlineProgram]; Esc switches
 * to normal mode, where Backspace moves the cursor left without deleting and `i` switches back.
 * Other keys do nothing in normal mode.
 */
class ModalProgram(prompt: String = "$ ", initial: String = "") : ReadlineProgram(prompt, initial) {
    var inserting = true
        private set

    override fun key(input: String, at: Int): Int {
        if (inserting) {
            // A lone Esc (not an arrow's sequence) switches mode.
            if (
                input[at] == '\u001b' &&
                    (at + 1 >= input.length || input[at + 1] != '[' && input[at + 1] != 'O')
            ) {
                inserting = false
                left()
                return 1
            }
            return super.key(input, at)
        }
        when (input[at]) {
            '\u007f',
            '\b' -> left()
            'i' -> inserting = true
            '\u001b' ->
                return if (at + 2 < input.length && (input[at + 1] == '[' || input[at + 1] == 'O'))
                    super.key(input, at)
                else 1
            '\r',
            '\n' -> return super.key(input, at)
        }
        return Character.charCount(input.codePointAt(at))
    }
}

/**
 * A password prompt with terminal echo off (`-echo`): accepts input and submits on Enter, while the
 * screen continues to show only [prompt] until Enter switches to [afterSubmitPrompt].
 */
class NoEchoProgram(
    private val prompt: String = "Secret: ",
    private val afterSubmitPrompt: String = "$ ",
) : ReadlineProgram(prompt) {
    private var active = true

    override val screenBeforeCursor: String
        get() = if (active) prompt else afterSubmitPrompt + line.substring(0, cursor)

    override val shownBeforeCursor: String
        get() = if (active) "" else super.shownBeforeCursor

    override fun key(input: String, at: Int): Int {
        val used = super.key(input, at)
        if (active && (input[at] == '\r' || input[at] == '\n')) active = false
        return used
    }
}

/**
 * A password prompt that echoes one [mask] character per entered code point (such as `sudo` with
 * `pwfeedback`), then switches to [afterSubmitPrompt] on Enter.
 */
class MaskedEchoProgram(
    private val prompt: String = "Passwort: ",
    private val mask: Char = '*',
    private val afterSubmitPrompt: String = "$ ",
) : ReadlineProgram(prompt) {
    private var active = true

    override val screenBeforeCursor: String
        get() =
            if (active) {
                prompt + mask.toString().repeat(line.codePointCount(0, cursor))
            } else {
                afterSubmitPrompt + line.substring(0, cursor)
            }

    override val shownBeforeCursor: String
        get() = if (active) "" else super.shownBeforeCursor

    override fun key(input: String, at: Int): Int {
        val used = super.key(input, at)
        if (active && (input[at] == '\r' || input[at] == '\n')) active = false
        return used
    }
}

/**
 * [program] behind a slow link: it takes the bytes at once, but the screen shows its line only as
 * of [lag] writes ago, and, with [random], may show part of the next write's echo. As time passes
 * ([settle]) more of the echo arrives, in order; call [catchUp] when the link settles completely.
 */
class SlowEcho(
    val program: KeyboardProgram,
    private val lag: Int,
    private val random: java.util.Random? = null,
) : KeyboardProgram by program {
    // The screens the program has shown that the link hasn't delivered whole, oldest first: the
    // screen shows the last one
    // it did ([whole]), or part of the next.
    private val pending = ArrayDeque<String>()
    private var whole = program.screenBeforeCursor
    private var screen = whole

    override fun receive(bytes: ByteArray) {
        program.receive(bytes)
        pending.addLast(program.screenBeforeCursor)
        while (pending.size > lag) arrive()
        if (random?.nextBoolean() == true) partly(begun = false)
    }

    private fun arrive() {
        whole = pending.removeFirst()
        screen = whole
    }

    // Part of the next write's echo, never less than shows: at least a char of it once [begun],
    // when it adds to the
    // screen; else (a deletion, say) all of it or, unless [begun], none.
    private fun partly(begun: Boolean) {
        val random = random ?: return
        val next = pending.firstOrNull() ?: return
        if (!next.startsWith(screen) || next.length <= whole.length) {
            if (begun || random.nextBoolean()) arrive()
            return
        }
        val from = maxOf(screen.length, if (begun) whole.length + 1 else 0)
        var cut = from + random.nextInt(next.length - from + 1)
        if (cut < next.length && Character.isLowSurrogate(next[cut])) cut++
        if (cut == next.length) arrive() else screen = next.substring(0, cut)
    }

    fun catchUp() {
        pending.clear()
        whole = program.screenBeforeCursor
        screen = whole
    }

    /**
     * Time passes until the desktop's check: some of the echo arrives, in order, the newest write's
     * perhaps not at all. After input ([armed]), something does, unless the newest write's echo has
     * begun: it begins within the watch's second (docs/keyboard.md, "Checking the line"), so the
     * watch either sees a change and waits on, or checks after a second unchanged with it begun.
     * Without [random], all of it.
     */
    fun settle(armed: Boolean) {
        val random = random ?: return catchUp()
        if (pending.isEmpty()) return
        val before = screen
        repeat(random.nextInt(pending.size + 1)) { arrive() }
        if (random.nextBoolean()) partly(begun = false)
        while (armed && screen == before && !begun) advance()
    }

    /**
     * The watch's limit after input, on a line that kept changing: by then the newest write's echo
     * has begun.
     */
    fun begin() {
        if (random == null) return catchUp()
        while (!begun) advance()
    }

    // Whether the newest write's echo has begun: all of it shows, or part.
    private val begun: Boolean
        get() = pending.isEmpty() || pending.size == 1 && screen != whole

    private fun advance() {
        if (pending.size == 1) partly(begun = true) else arrive()
    }

    /** Whether the screen shows all of the program's line. */
    val caughtUp: Boolean
        get() = screen == program.screenBeforeCursor

    override val screenBeforeCursor: String
        get() = screen
}

/**
 * [program] on a busy screen: output from elsewhere lands before the prompt on the cursor's own row
 * (a clock, or a job's notice without a newline), which the program doesn't take as input. Output
 * on other rows never reaches the cursor's line, so it is the program's alone.
 */
class NoisyScreen(val program: KeyboardProgram) : KeyboardProgram by program {
    private var noise = ""

    fun noise(text: String) {
        noise += text
    }

    override val screenBeforeCursor: String
        get() = noise + program.screenBeforeCursor
}

/**
 * [program] in a pane [width] cells wide (a char each here): its line wraps, and without OSC 133's
 * marks the desktop's watch recognizes a unique prompt on its first row; ambiguous starts keep the
 * cursor-row fallback.
 */
class WrappedScreen(val program: KeyboardProgram, private val width: Int) :
    KeyboardProgram by program {
    override fun command(screen: String): String {
        val markers = listOf("$ ", "# ", "% ", "> ", "❯ ")
        val starts = screen.indices.filter { at -> markers.any { screen.startsWith(it, at) } }
        val start = starts.singleOrNull()
        return if (start != null && start < width) desktopCommand(screen)
        else desktopCommand(screen.substring(screen.length / width * width))
    }
}

/**
 * A program that draws its own input box (docs/writing-program-plugins.md, "Shared helpers"): its
 * [plugin], the [box] it draws, and whether it draws a cursor that a full row ends at the next
 * row's start ([cursorWraps]), as Codex and Copilot CLI do where the row's wrap hangs space after
 * it.
 */
enum class Framed(val plugin: ProgramPlugin, val box: InputBox, val cursorWraps: Boolean) {
    CODEX(Codex, Codex.box, cursorWraps = true),
    CLAUDE_CODE(ClaudeCode, ClaudeCode.box, cursorWraps = false),
    GEMINI_CLI(GeminiCli, GeminiCli.box, cursorWraps = false),
    COPILOT_CLI(CopilotCli, CopilotCli.box, cursorWraps = true),
    AGY(Agy, Agy.box, cursorWraps = false),
}

/**
 * [program] in the input box that [framed]'s program draws, [columns] wide: its prompt, then its
 * line wrapped by that program's own model, a wide character on two cells.
 *
 * The terminal sees hard rows, so termlib's own reading takes the cursor's row alone, including its
 * indentation. Where the desktop [reads] the box through the program's plugin, [misread] says where
 * that reading doesn't draw the box.
 */
class FramedScreen(
    val program: KeyboardProgram,
    private val columns: Int,
    private val framed: Framed,
    reads: Boolean,
) : KeyboardProgram by program {
    private val box = framed.box
    private val plugin = framed.plugin.takeIf { reads }
    private val width = columns - box.indent - box.margin

    // The line and cursor last drawn, and the screen they drew.
    private var drawn: Triple<String, Int, TextScreen>? = null

    /** The box as the terminal shows it. */
    fun screen(): TextScreen {
        val (line, cursor) = program.line to program.cursor
        drawn?.let { (drawnLine, drawnCursor, screen) ->
            if (drawnLine == line && drawnCursor == cursor) return screen
        }
        return draw(line, cursor).also { drawn = Triple(line, cursor, it) }
    }

    private fun rows(line: String) = box.wrap.rows(line, width, cellsOf(line))

    private fun draw(line: String, cursor: Int): TextScreen {
        val rows = rows(line)
        var row = rows.indexOfLast { it.first <= cursor }
        var column = cellsOf(line).asList().subList(rows[row].first, cursor).sum()
        if (framed.cursorWraps && column >= width && row + 1 < rows.size) {
            row++
            column = 0
        }
        val indent = " ".repeat(box.indent)
        return TextScreen(
            rows.mapIndexed { at, it ->
                (if (at == 0) box.prompt else indent) + line.substring(it)
            },
            columns,
            row,
            box.indent + minOf(column, width),
            ::wide,
        )
    }

    // The box last read, and what [plugin] read of it: its line, or null where it reads none.
    private var read: Pair<TextScreen, String?>? = null

    private fun reading(screen: TextScreen): String? {
        read
            ?.takeIf { it.first === screen }
            ?.let {
                return it.second
            }
        return (plugin?.input(screen) as? ProgramInput.Line)?.beforeCursor.also {
            read = screen to it
        }
    }

    override val screenBeforeCursor: String
        get() = screen().let { reading(it) ?: it.text(it.cursorRow, 0, it.cursorColumn) }

    override fun command(screen: String): String =
        if (plugin != null) screen else desktopCommand(screen)

    /** With [plugin], what it reads of the box, which [misread] checks draws it. */
    override val shownBeforeCursor: String
        get() = if (plugin != null) screenBeforeCursor else program.shownBeforeCursor

    /**
     * What [plugin] read of the box, where no input draws the same box with the reading after the
     * line as typed up to where a reading can start: the line's start, one of its line breaks, a
     * row after three spaces or more (which read as a line break, docs/program-reference.md,
     * "Limits"), the cursor's row where only the spaces after the cursor on its line, which the box
     * doesn't draw, start that row at the cursor (as a line break typed there would, in Gemini
     * CLI's box), or the top row a taller box reads. A box taller than [MAX_BOX_ROWS] reads from
     * that many rows up as though its input started there, so a reading from there may instead draw
     * the box from there down, its prompt aside: text above can decide how the program draws those
     * rows, which the reading doesn't see (Claude Code and Copilot CLI place a long word by its
     * whole length, and Claude Code gives a space after a full row the next row's first cell,
     * undrawn). Likewise, `BoxReader` inspects at most one row below the cursor, so where a
     * [WholeWords] word continues past that row, the unseen tail below can decide how the word
     * wrapped and a reading may instead draw the rows read through that row. Or termlib's reading,
     * where the plugin reads none though no blank row parts the box (spaces that fill a row, say).
     * Keep any oracle allowance in `starts` narrow to the specific ambiguous program and box shape.
     */
    val misread: String?
        get() {
            if (plugin == null) return null
            val screen = screen()
            val reading =
                reading(screen)
                    ?: return screenBeforeCursor.takeIf {
                        (1 until screen.cursorRow).none { screen.text(it).isBlank() }
                    }
            val lineRows = rows(program.line)
            // When `cursorWraps` drew the cursor at the next row's start across a hanging space,
            // the screen after the cursor begins at that row's first character rather than the
            // undrawn hanging space already included in `reading`.
            val visualCursor = maxOf(program.cursor, lineRows[screen.cursorRow].first)
            val rest = program.line.substring(visualCursor)
            val top = screen.cursorRow - MAX_BOX_ROWS + 1
            if (top > 0 && draw(reading + rest, reading.length).showsFrom(screen, top)) return null
            val typed = program.line.substring(0, program.cursor)
            val rows = lineRows.map { it.first }.filter { it <= typed.length }
            val starts =
                listOf(0) +
                    typed.indices.filter { typed[it] == '\n' }.map { it + 1 } +
                    rows.filter { it >= 3 && typed.regionMatches(it - 3, "   ", 0, 3) } +
                    listOfNotNull(rows.getOrNull(top)) +
                    listOfNotNull(
                        typed.length.takeIf { it in rows && startedBySpaces(typed, rest) },
                    )
            if (
                starts.any {
                    draw(typed.substring(0, it) + reading + rest, it + reading.length)
                        .sameAs(screen)
                }
            ) {
                return null
            }
            val below = screen.cursorRow + 1
            if (box.wrap is WholeWords && wordContinuesPast(program.line, lineRows, below)) {
                val visibleRest = program.line.substring(visualCursor, lineRows[below].last + 1)
                if (
                    top > 0 &&
                        draw(reading + visibleRest, reading.length)
                            .showsWindow(screen, top..below, withPrompt = false)
                ) {
                    return null
                }
                if (
                    starts.any {
                        draw(typed.substring(0, it) + reading + visibleRest, it + reading.length)
                            .showsWindow(screen, 0..below, withPrompt = true)
                    }
                ) {
                    return null
                }
            }
            return reading
        }

    // Whether [line]'s wrapped row [row] splits a non-whitespace word onto row [row + 1].
    private fun wordContinuesPast(line: String, lineRows: List<IntRange>, row: Int): Boolean {
        if (row + 1 >= lineRows.size) return false
        val current = lineRows[row]
        val next = lineRows[row + 1]
        if (current.isEmpty() || next.isEmpty() || current.last + 1 != next.first) return false
        return line[current.last] !in " \t\n" && line[next.first] !in " \t\n"
    }

    // Whether only spaces follow the cursor on its line, and they alone start a row at the cursor:
    // the line up to it, drawn
    // alone, starts none there.
    private fun startedBySpaces(typed: String, rest: String): Boolean {
        val spaces = rest.substringBefore('\n')
        return spaces.isNotEmpty() &&
            spaces.all { it == ' ' } &&
            rows(typed).none { it.first == typed.length }
    }

    // Whether this box, drawn from its input's start, shows [screen]'s rows from row [top] down and
    // its cursor, the prompt
    // that starts it aside.
    private fun TextScreen.showsFrom(screen: TextScreen, top: Int) =
        rows == screen.rows - top &&
            cursorRow + top == screen.cursorRow &&
            cursorColumn == screen.cursorColumn &&
            (0 until rows).all {
                text(it, box.indent, columns) == screen.text(top + it, box.indent, columns)
            }

    // Whether this box shows [screen]'s rows in [window] and its cursor. When [framed.cursorWraps]
    // appends a trailing blank virtual-cursor row after a full cut row, allow that single row.
    private fun TextScreen.showsWindow(
        screen: TextScreen,
        window: IntRange,
        withPrompt: Boolean,
    ): Boolean {
        val count = window.last - window.first + 1
        val trailingBlank =
            framed.cursorWraps && rows == count + 1 && text(count, box.indent, columns).isBlank()
        if (rows != count && !trailingBlank) return false
        if (cursorRow + window.first != screen.cursorRow || cursorColumn != screen.cursorColumn) {
            return false
        }
        val from = if (withPrompt) 0 else box.indent
        return (0 until count).all {
            text(it, from, columns) == screen.text(window.first + it, from, columns)
        }
    }

    /**
     * Whether [editor] holds an input the box shows though [plugin] reads another that draws the
     * same rows (docs/program-reference.md, "Limits"): the end of the line as typed, back past
     * where the reading last parts from it. Where an intermediate blank row forces a `Generic`
     * fallback (the cursor's row alone, as [misread] allows), an active [composing] span straddling
     * the wrap or [unconfirmed] text whose prefix matches the cursor row's tail also stays held
     * until the line moves on.
     */
    fun showsToo(
        editor: String,
        composing: Boolean = false,
        unconfirmed: Boolean = false,
    ): Boolean {
        if (plugin == null) return false
        val screen = screen()
        val typed = program.line.substring(0, program.cursor)
        val shown = screenBeforeCursor
        if (reading(screen) == null) {
            if ((1 until screen.cursorRow).none { screen.text(it).isBlank() }) return false
            val echoedPrefix =
                unconfirmed &&
                    (1..minOf(shown.length, editor.length)).any {
                        shown.endsWith(editor.substring(0, it))
                    }
            return shown != typed &&
                typed.endsWith(editor) &&
                editor.length > typed.commonSuffixWith(shown).length &&
                (composing || echoedPrefix)
        }
        return shown != typed &&
            typed.endsWith(editor) &&
            editor.length > typed.commonSuffixWith(shown).length
    }
}

/**
 * An editor and its plugin (docs/program-reference.md, "The plugins"), as it draws a line too long
 * for a row.
 */
enum class Drawn(val plugin: ProgramPlugin) {
    /** On the rows after, the terminal wrapping them (vim's insert mode). */
    VIM(Vim),

    /** On the rows after, each it goes on from ending in `\` in its last column. */
    EMACS(Emacs),

    /**
     * On its row, scrolled sideways as the cursor nears the edge, `<` in reverse video where its
     * start is out of view.
     */
    NANO(Nano),
}

/**
 * [program]'s line in [drawn]'s editor, [columns] wide, read through its plugin: the desktop's
 * watch takes the plugin's reading, which for nano holds only as much of the line's end as the
 * screen shows.
 */
class EditorScreen(
    val program: KeyboardProgram,
    private val columns: Int,
    private val drawn: Drawn,
) : KeyboardProgram by program {
    fun screen(): TextScreen {
        val (line, cursor) = program.line to program.cursor
        if (drawn == Drawn.NANO) {
            // nano's own rule, near enough: none until the cursor nears the edge, then in steps
            // that keep it 6 columns in.
            val start = if (cursor + 2 < columns) 0 else cursor - 6 - (cursor - 6) % (columns - 8)
            val shown = if (start == 0) line else "<" + line.substring(start + 1)
            return TextScreen(
                listOf(shown.take(columns)),
                columns,
                0,
                cursor - start,
                inverse = if (start == 0) emptySet() else setOf(0 to 0),
            )
        }
        val width = if (drawn == Drawn.EMACS) columns - 1 else columns
        val rows =
            line
                .chunked(width)
                .ifEmpty { listOf("") }
                .let { if (line.length % width == 0 && line.isNotEmpty()) it + "" else it }
        val drawnRows = rows.mapIndexed { at, row ->
            if (drawn == Drawn.EMACS && at < rows.lastIndex) "$row\\" else row
        }
        return TextScreen(
            drawnRows + "-- INSERT --",
            columns,
            cursor / width,
            cursor % width,
            wrapped = (0 until rows.lastIndex).toSet(),
        )
    }

    override val screenBeforeCursor: String
        get() = (drawn.plugin.input(screen()) as ProgramInput.Line).beforeCursor

    override fun command(screen: String): String = screen

    /** nano shows only the line's end as it scrolls. */
    override val shownBeforeCursor: String
        get() = if (drawn == Drawn.NANO) screenBeforeCursor else program.shownBeforeCursor
}

// Whether two screens show the same rows and cursor.
private fun TextScreen.sameAs(other: TextScreen) =
    rows == other.rows &&
        cursorRow == other.cursorRow &&
        cursorColumn == other.cursorColumn &&
        (0 until rows).all { text(it) == other.text(it) }

/**
 * The command in [row], the cursor's row before the cursor, as the desktop's watch takes it without
 * OSC 133's marks.
 */
fun desktopCommand(row: String): String {
    val marker =
        listOf("$ ", "# ", "% ", "> ", "\u276f ")
            .mapNotNull { marker -> row.indexOf(marker).takeIf { it >= 0 }?.plus(marker.length) }
            .minOrNull()
    return marker?.let(row::substring) ?: row
}
