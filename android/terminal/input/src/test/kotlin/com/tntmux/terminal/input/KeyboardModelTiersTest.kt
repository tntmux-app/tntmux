package com.tntmux.terminal.input

import com.tntmux.programs.BoxReader
import com.tntmux.programs.MAX_BOX_ROWS
import com.tntmux.terminal.input.KeyboardStep.Commit
import com.tntmux.terminal.input.KeyboardStep.Compose
import com.tntmux.terminal.input.KeyboardStep.Delete
import com.tntmux.terminal.input.KeyboardStep.Key
import com.tntmux.terminal.input.KeyboardStep.Select
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.asKotlinRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The keyboard model's tiers beyond its positive cases (docs/keyboard.md, "Model tiers"): the
 * programs it types into, the negative matrix (every capability after every other), and adversarial
 * sequences checking the invariants (docs/keyboard.md, "Invariants") after every step. Plain JVM,
 * over [KeyboardSimulation].
 */
class KeyboardModelTiersTest {
    /**
     * A capability: its keyboard sequence, and what it does to the text before the terminal's
     * cursor, given that text and how much of it the editor held when the sequence began; and, if
     * [editor] is given, the editor's text it leaves, given the editor's text before.
     */
    private class Capability(
        val name: String,
        val steps: (KeyboardSimulation) -> List<KeyboardStep>,
        val editor: ((String) -> String)? = null,
        val expect: (String, Int) -> String?,
    ) {
        constructor(
            name: String,
            steps: (KeyboardSimulation) -> List<KeyboardStep>,
            editor: ((String) -> String)? = null,
            expect: (String) -> String?,
        ) : this(name, steps, editor, { before, _ -> expect(before) })
    }

    private val capabilities =
        listOf(
            Capability("typing", { listOf(Commit("x")) }) { it + "x" },
            Capability("swiped word", { listOf(Commit(" hello")) }) { "$it hello" },
            Capability("composition", { listOf(Compose("ab"), Compose("abc"), Commit("abc ")) }) {
                it + "abc "
            },
            Capability("confirmed composition", { listOf(Compose("go"), Commit("go")) }) {
                it + "go"
            },
            Capability(
                "autocorrect",
                {
                    listOf(
                        Commit(" becuase"),
                        KeyboardStep.Settle,
                        KeyboardStep.BeginBatch,
                        KeyboardStep.Region(it.editorText.length + 1, it.editorText.length + 8),
                        Commit("because "),
                        KeyboardStep.EndBatch,
                    )
                },
            ) {
                "$it because "
            },
            Capability(
                "suggestion correction",
                {
                    listOf(
                        Commit(" helo"),
                        KeyboardStep.Settle,
                        KeyboardStep.Replace(
                            it.editorText.length + 1,
                            it.editorText.length + 5,
                            "hello",
                        ),
                    )
                },
            ) {
                "$it hello"
            },
            Capability("deletion", { listOf(Delete(1, 0)) }) { it.dropLastCodePoint() },
            Capability("deletion in characters", { listOf(KeyboardStep.DeletePoints(1, 0)) }) {
                it.dropLastCodePoint()
            },
            Capability(
                "Backspace key",
                { listOf(Key(KeyName.DEL), Key(KeyName.DEL, down = false)) },
            ) {
                it.dropLastCodePoint()
            },
            // It reaches what the editor holds: after a key cleared it (an arrow, say), only the
            // keyboard's words since
            // (docs/keyboard.md, "Capabilities").
            Capability(
                "delete gesture",
                {
                    val end = it.editorText.length
                    val start = (end - 2).coerceAtLeast(0)
                    listOf(Select(start, end), Select(end, end), Delete(end - start, 0))
                },
            ) { before, held ->
                before.dropLast(minOf(2, held))
            },
            Capability(
                "glide, then Backspace",
                {
                    val end = it.editorText.length
                    listOf(
                        Select((end - 2).coerceAtLeast(0), (end - 2).coerceAtLeast(0)),
                        Key(KeyName.DEL),
                        Key(KeyName.DEL, down = false),
                    )
                },
            ) {
                it.dropLastCodePoint()
            },
            Capability(
                "Enter and its replay",
                {
                    listOf(
                        Compose("ls"),
                        Key(KeyName.ENTER),
                        Key(KeyName.ENTER, down = false),
                        Commit("ls"),
                    )
                },
            ) {
                ""
            },
            // Gboard's Shift is a key: the editor stays, so the keyboard keeps its Shift for the
            // word it then commits.
            Capability(
                "Shift",
                { listOf(Key(KeyName.SHIFT), Key(KeyName.SHIFT, down = false), Commit("H")) },
                editor = { it + "H" },
            ) {
                it + "H"
            },
            Capability("emoji", { listOf(Commit("😀"), Delete(2, 0)) }) { it },
            Capability("shortcut", { listOf(KeyboardStep.Sticky, Commit("u")) }) { "" },
            Capability("input past the keyboard", { listOf(KeyboardStep.Bypass("z")) }) {
                it + "z"
            },
            Capability("restart", { listOf(KeyboardStep.Restart, Commit("r")) }) { it + "r" },
            Capability("monitoring keyboard", { listOf(KeyboardStep.Monitor, Commit("m")) }) {
                it + "m"
            },
            // The shell takes bracketed pastes at its prompt (bash 5.1's default), and the fallback
            // is for one that doesn't.
            Capability("multi-line paste", { listOf(Commit("echo 1\necho 2")) }) {
                it + "echo 1\necho 2"
            },
            Capability(
                "multi-line commit",
                {
                    listOf(
                        KeyboardStep.PasteMode(false),
                        Commit("echo 1\necho 2"),
                        KeyboardStep.PasteMode(true),
                    )
                },
            ) {
                "echo 2"
            },
        )

    @Test
    fun eachProgramTakesTheKeyboardsLine() {
        // A readline-like editor: what the keyboard's editor holds is always what the screen shows
        // before the cursor.
        val shell = KeyboardSimulation(ReadlineProgram(initial = "echo"))
        shell.runAll(
            listOf(
                Commit(" one"),
                Compose("tw"),
                Compose("two"),
                Commit("two "),
                Delete(1, 0),
                Key(KeyName.DEL),
                KeyboardStep.Settle,
            ),
        )
        assertEquals("echo onetw", shell.program.line)
        assertEquals("echo onetw", shell.editorText)
        // Its arrows, history, Ctrl-U and Ctrl-W, past the keyboard: the editor waits for the line,
        // then holds it once it
        // has been unchanged a second (the check after its change may show the screen before their
        // echo).
        val settled = listOf(KeyboardStep.Settle, KeyboardStep.Settle)
        shell.runAll(listOf(KeyboardStep.Bypass("\u001b[D")) + settled)
        assertEquals("echo onet", shell.editorText)
        shell.runAll(
            listOf(Commit("X"), KeyboardStep.Bypass("\u0017")) +
                settled +
                KeyboardStep.Bypass("\r\u001b[A") +
                settled,
        )
        assertEquals(listOf("echo w"), shell.program.submitted)
        assertEquals("echo w", shell.editorText)
        shell.runAll(listOf(KeyboardStep.Bypass("\u0015")) + settled)
        assertEquals("", shell.program.line)

        // A modal editor's normal mode takes Backspace as a motion: nothing breaks, and the editor
        // holds the line again
        // once it settles.
        val modal = ModalProgram(initial = "ls -la")
        val vi = KeyboardSimulation(modal)
        vi.runAll(
            listOf(
                KeyboardStep.Bypass("\u001b"),
                KeyboardStep.Settle,
                Key(KeyName.DEL),
                Key(KeyName.DEL, down = false),
                Delete(1, 0),
            ) + settled,
        )
        assertFalse(modal.inserting)
        assertEquals("ls -la", modal.line)
        assertEquals(desktopCommand(modal.screenBeforeCursor), vi.editorText)

        // A slow link, its screen a write behind, whose newest echo has only begun when the desktop
        // checks (after the
        // screen's change, or a second after the input): the keyboard's words stay while it is
        // partial, and are confirmed
        // once it arrives.
        val stalled =
            object : Random() {
                override fun nextBoolean() = false

                override fun nextInt(bound: Int) = 0
            }
        val slow = SlowEcho(ReadlineProgram(initial = "echo"), lag = 1, stalled)
        val link = KeyboardSimulation(slow)
        link.runAll(listOf(Commit(" hi"), KeyboardStep.Settle))
        assertEquals("$ echo ", slow.screenBeforeCursor)
        assertEquals("echo hi", link.editorText)
        link.runAll(listOf(Commit(" the"), Commit("re"), KeyboardStep.Settle))
        assertEquals("$ echo hi ther", slow.screenBeforeCursor)
        assertEquals("echo hi there", link.editorText)
        link.runAll(listOf(KeyboardStep.CatchUp, KeyboardStep.Settle))
        assertEquals("echo hi there", link.editorText)
        assertEquals("echo hi there", slow.line)

        // A noisy screen: output before the prompt on the cursor's row isn't the line's, and is
        // never deleted.
        val noisy = NoisyScreen(ReadlineProgram(initial = "git"))
        val busy = KeyboardSimulation(noisy)
        busy.runAll(
            listOf(
                KeyboardStep.Noise("[1]+ Done "),
                KeyboardStep.Settle,
                Commit(" log"),
                KeyboardStep.Settle,
                Delete(20, 0),
                KeyboardStep.Settle,
            ),
        )
        assertEquals("", noisy.line)

        // A uniquely identified prompt keeps the logical input through a soft wrap, including a
        // fresh editor.
        val wrapped = WrappedScreen(ReadlineProgram(initial = "echo"), width = 8)
        val pane = KeyboardSimulation(wrapped)
        pane.runAll(listOf(Commit(" the quick fox"), KeyboardStep.Settle, KeyboardStep.Settle))
        assertEquals("echo the quick fox", pane.editorText)
        pane.runAll(listOf(KeyboardStep.Restart, KeyboardStep.Settle))
        assertEquals("echo the quick fox", pane.editorText)

        // Pure -echo and masked-echo password prompts transition once to plain keys with zero
        // restart loops, preserve every character through Enter, and restore the full editor once
        // the shell prompt returns.
        val noEcho = NoEchoProgram()
        val secret = KeyboardSimulation(noEcho)
        secret.runAll(
            listOf(
                Commit("s3c"),
                KeyboardStep.Settle,
                Commit("r3t!"),
                KeyboardStep.Settle,
                Key(KeyName.ENTER),
                Key(KeyName.ENTER, down = false),
            ) + settled,
        )
        assertEquals(1, secret.noEchoTransitions)
        assertEquals(0, secret.restarts)
        assertEquals(listOf("s3cr3t!"), noEcho.submitted)

        val masked = MaskedEchoProgram()
        val pw = KeyboardSimulation(masked)
        pw.runAll(
            listOf(
                Commit("ab"),
                KeyboardStep.Settle,
                KeyboardStep.Settle,
                Commit("cd"),
                KeyboardStep.Settle,
                Key(KeyName.ENTER),
                Key(KeyName.ENTER, down = false),
                Commit("echo ok"),
            ) + settled,
        )
        assertEquals(1, pw.noEchoTransitions)
        assertEquals(0, pw.restarts)
        assertEquals(listOf("abcd"), masked.submitted)
        assertEquals("echo ok", pw.editorText)
    }

    // The screens the matrix types on: as it is, the line soft-wrapped at 8 and at 13 cells, and
    // each program's own
    // input box read through its plugin (docs/writing-program-plugins.md, "Shared helpers").
    private val screens =
        listOf<Pair<String, (KeyboardProgram) -> KeyboardProgram>>(
            "plain" to { it },
            "wrapped at 8" to { WrappedScreen(it, 8) },
            "wrapped at 13" to { WrappedScreen(it, 13) },
        ) +
            Framed.entries.map { framed ->
                "${framed.plugin.label}'s box" to
                    { it: KeyboardProgram ->
                        FramedScreen(it, 20, framed, reads = true)
                    }
            }

    @Test
    fun everyCapabilityStillWorksAfterEveryOther() {
        val failures = mutableListOf<String>()
        for (first in capabilities) {
            for (then in capabilities) for ((screenName, screen) in screens) {
                val program = ReadlineProgram(initial = "echo one", bracketedPaste = true)
                val sim = KeyboardSimulation(screen(program))
                val steps = mutableListOf<KeyboardStep>()
                fun run(more: List<KeyboardStep>) = more.forEach {
                    steps += it
                    sim.run(it)
                }
                try {
                    run(first.steps(sim))
                    run(listOf(KeyboardStep.Settle, KeyboardStep.Settle))
                    val before = sim.program.line.substring(0, sim.program.cursor)
                    val editor = sim.editorText
                    val held = editor.length
                    run(then.steps(sim))
                    val editorAfter = then.editor?.invoke(editor)
                    if (editorAfter != null && sim.editorText != editorAfter) {
                        failures +=
                            "${then.name} after ${first.name} ($screenName): the editor went from ${KeyboardSimulation.escaped(editor)} to " +
                                "${KeyboardSimulation.escaped(sim.editorText)}, expected ${KeyboardSimulation.escaped(editorAfter)} ($steps)"
                    }
                    run(listOf(KeyboardStep.Settle))
                    val expected = then.expect(before, held)
                    val after = sim.program.line.substring(0, sim.program.cursor)
                    if (expected != null && after != expected) {
                        failures +=
                            "${then.name} after ${first.name} ($screenName): ${KeyboardSimulation.escaped(after)}, expected ${KeyboardSimulation.escaped(expected)} " +
                                "($steps)"
                    }
                } catch (violation: KeyboardViolation) {
                    failures +=
                        "${then.name} after ${first.name} ($screenName): ${violation.message} ($steps)"
                }
            }
        }
        assertEquals(
            "of ${capabilities.size * capabilities.size * screens.size} pairs:\n" +
                failures.joinToString("\n"),
            emptyList<String>(),
            failures,
        )
    }

    @Test
    fun swipesAcrossAProgramsOwnWrapsKeepItsLineThroughItsPlugin() {
        // docs/program-reference.md, "Enter timing and wrapped input": the AI coding CLIs wrap
        // their own input boxes, so
        // the terminal sees hard rows. Each word swiped, as Gboard sends it, then the output
        // settles.
        val words = "the quick brown fox jumps over the lazy dog while the cat sleeps".split(" ")
        val swipes =
            words.withIndex().flatMap { (at, word) ->
                listOf(
                    Commit(if (at == 0) word else " $word"),
                    KeyboardStep.Settle,
                    KeyboardStep.Settle,
                )
            }
        // Counts the settles that rewrite the editor. The keyboard drops a gesture whose editor is
        // rewritten under it (the "Enter timing and wrapped input" section of
        // `docs/program-reference.md` describes a swipe canceled after a wrap).
        fun rewrites(sim: KeyboardSimulation) = swipes.count { step ->
            val before = sim.editorText
            sim.run(step)
            step == KeyboardStep.Settle && sim.editorText != before
        }
        for (framed in Framed.entries) {
            val sim =
                KeyboardSimulation(
                    FramedScreen(ReadlineProgram(prompt = ""), columns = 20, framed, reads = true),
                )
            assertEquals("$framed: no settle rewrites the editor", 0, rewrites(sim))
            assertEquals("$framed: nor restarts the keyboard", 0, sim.restarts)
            assertEquals(words.joinToString(" "), sim.editorText)
            // A fresh editor holds all of it too, for the keyboard's suggestions.
            sim.runAll(listOf(KeyboardStep.Restart, KeyboardStep.Settle))
            assertEquals(words.joinToString(" "), sim.editorText)
        }

        // termlib's own reading takes the cursor's row alone, including its indentation. At each
        // of the 4 wraps the keyboard's words aren't on it, so the editor is emptied and the
        // keyboard restarts, which can cancel a swipe under way. The next word's settle rewrites
        // the editor to the row, and its suggestions are the row's, unrelated to the line
        // (docs/program-reference.md, "Enter timing and wrapped input").
        val generic =
            KeyboardSimulation(
                FramedScreen(
                    ReadlineProgram(prompt = ""),
                    columns = 20,
                    Framed.CODEX,
                    reads = false,
                ),
            )
        assertEquals(4 + 3, rewrites(generic))
        assertEquals(4, generic.restarts)
        generic.runAll(listOf(KeyboardStep.Restart, KeyboardStep.Settle))
        assertEquals("  sleeps", generic.editorText)
    }

    @Test
    fun swipesAcrossAnEditorsWrapsKeepItsLineThroughItsPlugin() {
        // docs/program-reference.md, "The plugins": vim's line wrapped by the terminal, emacs's
        // marked with `\`. Each
        // word swiped, as Gboard sends it, then the output settles: the keyboard never restarts,
        // and the editor holds
        // the whole line.
        val words = "the quick brown fox jumps over the lazy dog while the cat sleeps".split(" ")
        val swipes =
            words.withIndex().flatMap { (at, word) ->
                listOf(
                    Commit(if (at == 0) word else " $word"),
                    KeyboardStep.Settle,
                    KeyboardStep.Settle,
                )
            }
        for (drawn in listOf(Drawn.VIM, Drawn.EMACS)) {
            val sim =
                KeyboardSimulation(EditorScreen(ReadlineProgram(prompt = ""), columns = 20, drawn))
            sim.runAll(swipes)
            assertEquals("$drawn", 0, sim.restarts)
            assertEquals("$drawn", words.joinToString(" "), sim.editorText)
        }
        // nano's line scrolls sideways behind `<`, showing only its end. Its plugin reads that end
        // without the mark, a tail of
        // the text last echoed then the words since, which the model takes as their echo: no scroll
        // restarts the keyboard.
        // The editor then holds the end the screen shows.
        val nano =
            KeyboardSimulation(EditorScreen(ReadlineProgram(prompt = ""), columns = 20, Drawn.NANO))
        nano.runAll(swipes)
        assertEquals(0, nano.restarts)
        assertEquals(words.joinToString(" "), nano.program.line)
        assertEquals(nano.program.screenBeforeCursor, nano.editorText)
    }

    @Test
    fun aBoxTallerThanItsReadingKeepsTheKeyboard() {
        // A plugin reads at most MAX_BOX_ROWS of a box, from that many rows up, so past them its
        // reading holds only the
        // line's end, a row less at each wrap. A tail of the text last echoed, then the words
        // since, is their echo, so the
        // editor takes it as it is and the keyboard never restarts.
        val words = (1..156).map { "w%03d".format(it) + listOf("", "x", "yz", "abc")[it % 4] }
        val swipes =
            words.withIndex().flatMap { (at, word) ->
                listOf(
                    Commit(if (at == 0) word else " $word"),
                    KeyboardStep.Settle,
                    KeyboardStep.Settle,
                )
            }
        for (framed in Framed.entries) {
            val sim =
                KeyboardSimulation(
                    FramedScreen(ReadlineProgram(prompt = ""), columns = 20, framed, reads = true),
                )
            sim.runAll(swipes)
            assertEquals("$framed", 0, sim.restarts)
            assertEquals(words.joinToString(" "), sim.program.line)
            // The editor holds the reading: the line's end, from MAX_BOX_ROWS rows up.
            assertEquals("$framed", sim.program.screenBeforeCursor, sim.editorText)
            assertTrue(
                "$framed",
                sim.editorText.count { it == ' ' } > MAX_BOX_ROWS &&
                    sim.program.line.endsWith(sim.editorText),
            )
        }
    }

    @Test
    fun aBoxTallerThanItsReadingReadsAsThoughItsInputStartedThere() {
        // Claude Code starts a long word on a row of its own where that takes fewer rows, so where
        // a word 33 rows long
        // starts depends on its whole length. Then ` ?`: after the full row, the space takes the
        // next row's first cell,
        // undrawn, so the 32 rows read show no space before `?` and read without one
        // (docs/program-reference.md,
        // "Limits"). Put back into the whole line, that reading would move the word up a row, far
        // above the rows read:
        // the reading draws only those rows.
        val sim =
            KeyboardSimulation(
                FramedScreen(
                    ReadlineProgram(prompt = ""),
                    columns = 23,
                    Framed.CLAUDE_CODE,
                    reads = true,
                ),
            )
        val word = "x".repeat(19 * 33)
        sim.runAll(
            listOf(
                Commit("go"),
                KeyboardStep.Settle,
                Commit(" $word"),
                KeyboardStep.Settle,
                KeyboardStep.Settle,
                Commit(" ?"),
                KeyboardStep.Settle,
                KeyboardStep.Settle,
            ),
        )
        assertEquals("go $word ?", sim.program.line)
        assertEquals(word.takeLast(19 * (MAX_BOX_ROWS - 1)) + "?", sim.program.screenBeforeCursor)
    }

    @Test
    fun wholeWordsReadingDrawsTheReadWindowWhenAWordContinuesPastTheRowBelow() {
        // docs/program-reference.md, "Limits": `BoxReader` reads at most one row below the cursor.
        // In `WholeWords` programs (Claude Code, Copilot CLI), a word continuing past that row can
        // take fewer rows on its own only after two leading spaces, while its visible prefix takes
        // fewer rows after one space. `FramedScreen.misread` accepts the reading when it draws the
        // read window through `cursorRow + 1`.
        fun withCursorInsideWord(framed: Framed, line: String, cursor: Int): FramedScreen {
            val readline = ReadlineProgram(prompt = "", initial = line)
            readline.receive("\u001b[D".repeat(line.length - cursor).encodeToByteArray())
            return FramedScreen(readline, columns = 23, framed, reads = true)
        }

        // Claude Code (width = 19): 56 = 3 * 19 - 1 fits in 3 rows after 1 space, so 2 spaces move
        // it to row 1; rows 0..2 show a 38-char prefix (2 * 19) where 1 space already wraps.
        val claude = withCursorInsideWord(Framed.CLAUDE_CODE, "  " + "a".repeat(56), cursor = 3)
        assertEquals(" a", claude.screenBeforeCursor)
        assertNull(claude.misread)

        // Copilot CLI (width = 18, `cursorWraps = true`): 53 = 3 * 18 - 1 triggers the same
        // ambiguity and adds a trailing blank virtual-cursor row when drawing the 36-char window.
        val copilot = withCursorInsideWord(Framed.COPILOT_CLI, "  " + "a".repeat(53), cursor = 3)
        assertEquals(" a", copilot.screenBeforeCursor)
        assertNull(copilot.misread)

        // Both top (`MAX_BOX_ROWS`) and bottom (`cursorRow + 1`) clipped at once in Claude Code:
        // rows 1..33 hold a 33-row word, row 34 starts with a hidden carried space before `bb  `,
        // and row 35 starts a 53-char word (2 * 19 + 15) whose unseen tail on row 37 makes 1 space
        // fit while 2 spaces wrap.
        val longPrefix = "go " + "x".repeat(19 * 33) + " bb  "
        val tallLine = longPrefix + "a".repeat(53)
        val tallClaude =
            withCursorInsideWord(Framed.CLAUDE_CODE, tallLine, cursor = longPrefix.length + 1)
        assertEquals("x".repeat(19 * 30) + "bb a", tallClaude.screenBeforeCursor)
        assertNull(tallClaude.misread)

        // Nightly seed that moves the cursor into row 1 of a 216-row Claude Code word.
        val seed = 246984674590493L
        assertNull(
            "seed $seed",
            KeyboardSequences.failure(seed, KeyboardSequences.generate(seed, length = 60)),
        )
    }

    @Test
    fun aWordExactlyARowWideThenASwipeCostsOneRestart() {
        // docs/program-reference.md, "Limits": Codex draws a word exactly a row wide then a space
        // as it draws one longer
        // word, which its plugin reads. The keyboard's words aren't in that reading, so a check
        // drops them, restarting
        // the keyboard once, and the editor then holds the reading; what Codex holds is untouched.
        // (The random tier's
        // widths can't fit its words to a row.)
        val sim =
            KeyboardSimulation(
                FramedScreen(
                    ReadlineProgram(prompt = ""),
                    columns = 20,
                    Framed.CODEX,
                    reads = true,
                ),
            )
        sim.runAll(
            listOf(
                Commit("abcdefghijklmnopq"),
                KeyboardStep.Settle,
                KeyboardStep.Settle,
                Commit(" now"),
                KeyboardStep.Settle,
                KeyboardStep.Settle,
                KeyboardStep.Settle,
            ),
        )
        assertEquals(1, sim.restarts)
        assertEquals("abcdefghijklmnopqnow", sim.editorText)
        assertEquals("abcdefghijklmnopq now", sim.program.line)
    }

    @Test
    fun spacesAfterTheCursorThatStartItsRowInGeminiClisBoxReadAsALineBreak() {
        // docs/program-reference.md, "Limits": Gemini CLI's text 14 cells wide here.
        // `the quick fox ` fills a row, so the
        // space after the cursor, undrawn, ends the row before the one typed, which is dropped, and
        // the cursor starts
        // the next row, shown blank, as after a line break, which its plugin reads. The reading
        // draws the box from
        // there, as the line was typed. The key past the keyboard has reset its editor already,
        // which then holds the
        // reading, with no restart.
        fun typed(framed: Framed, steps: List<KeyboardStep>, left: Int): KeyboardSimulation {
            val program =
                FramedScreen(
                    ReadlineProgram(prompt = "", bracketedPaste = true),
                    columns = 20,
                    framed,
                    reads = true,
                )
            val sim = KeyboardSimulation(program)
            sim.runAll(
                steps +
                    KeyboardStep.Settle +
                    List(left) { KeyboardStep.Bypass("\u001b[D") } +
                    List(3) { KeyboardStep.Settle },
            )
            return sim
        }
        val sim = typed(Framed.GEMINI_CLI, listOf(Commit("the quick fox  ")), left = 1)
        val framed = sim.program as FramedScreen
        assertEquals("the quick fox  ", framed.program.line)
        assertEquals(14, framed.program.cursor)
        assertEquals("", framed.screenBeforeCursor)
        assertNull(framed.misread)
        assertEquals(0, sim.restarts)
        assertEquals("", sim.editorText)

        // The same where another line follows those spaces.
        val more =
            typed(Framed.GEMINI_CLI, listOf(Commit("the quick fox  "), Commit("\nmore")), left = 6)
                .program as FramedScreen
        assertEquals("the quick fox  \nmore" to 14, more.program.line to more.program.cursor)
        assertEquals("", more.screenBeforeCursor)
        assertNull(more.misread)

        // Codex and Copilot CLI start a row at the cursor there without the spaces after it, and
        // read the line.
        val codex =
            typed(Framed.CODEX, listOf(Commit("the quick brownie  ")), left = 2).program
                as FramedScreen
        assertEquals("the quick brownie", codex.screenBeforeCursor)
        val copilot =
            typed(Framed.COPILOT_CLI, listOf(Commit("abcdefghijklmn   ")), left = 2).program
                as FramedScreen
        assertEquals("abcdefghijklmn ", copilot.screenBeforeCursor)
    }

    @Test
    fun blankRowGenericFallbackAllowsWrappedCompositionAndEchoedPrefix() {
        // docs/program-reference.md, "Limits": a blank row parts an `InputBox` so the plugin falls
        // back to `Generic` (the cursor's row alone). An active composition straddling the wrap or
        // unconfirmed words whose prefix matches the cursor row's tail stay held until the line
        // moves on.
        val composingScreen =
            FramedScreen(
                ReadlineProgram(prompt = "", initial = "framed\n\n"),
                columns = 15,
                Framed.CODEX,
                reads = true,
            )
        val composingSim = KeyboardSimulation(composingScreen)
        composingSim.runAll(
            listOf(
                Commit("status"),
                Commit(" git"),
                Commit("becuase"),
                Compose("bec"),
                KeyboardStep.Settle,
                KeyboardStep.Settle,
                KeyboardStep.Settle,
            ),
        )
        composingSim.checkSettledLine()
        assertEquals("  c", composingSim.program.screenBeforeCursor)
        assertEquals("bec", composingSim.editorText)
        assertTrue(composingSim.composing)
        assertFalse(composingScreen.showsToo("bec", composing = false, unconfirmed = true))

        // Unconfirmed repeated characters across a blank-row wrap still satisfy
        // `hasEchoedContextPrefix` against the cursor row's tail without tripping Invariant 4.
        val repeatedScreen =
            FramedScreen(
                ReadlineProgram(prompt = "", initial = "framed\n\n"),
                columns = 15,
                Framed.CODEX,
                reads = true,
            )
        val repeatedSim = KeyboardSimulation(repeatedScreen)
        repeatedSim.runAll(
            listOf(
                Commit("status"),
                Commit(" git"),
                KeyboardStep.Restart,
                Commit("x".repeat(37)),
                KeyboardStep.Settle,
                KeyboardStep.Settle,
                KeyboardStep.Settle,
            ),
        )
        repeatedSim.checkSettledLine()
        assertEquals("  xxxx", repeatedSim.program.screenBeforeCursor)
        assertEquals("x".repeat(37), repeatedSim.editorText)
        assertTrue(repeatedSim.model.hasUnconfirmedText)
        assertFalse(repeatedScreen.showsToo("x".repeat(37), composing = false, unconfirmed = false))

        // Without a plugin reading (`reads = false`) or without an intermediate blank row,
        // `showsToo` stays false.
        val noPluginScreen =
            FramedScreen(
                ReadlineProgram(prompt = "", initial = "framed\n\nstatus gitbecuasebec"),
                columns = 15,
                Framed.CODEX,
                reads = false,
            )
        assertFalse(noPluginScreen.showsToo("bec", composing = true, unconfirmed = true))
        val noBlankRowScreen =
            FramedScreen(
                ReadlineProgram(prompt = "", initial = "framedstatus"),
                columns = 15,
                Framed.CODEX,
                reads = true,
            )
        assertFalse(noBlankRowScreen.showsToo("framedstatus", composing = true, unconfirmed = true))

        // Nightly seeds that exercise blank-row `Generic` fallback.
        for (seed in listOf(277279927011303L, 281251672641121L, 24846120311539L, 2094599957983L)) {
            val steps = KeyboardSequences.generate(seed, length = 60)
            assertNull("seed $seed", KeyboardSequences.failure(seed, steps))
        }
    }

    private class AdversarialFailure(
        val steps: List<KeyboardStep>,
        val violation: KeyboardViolation,
    )

    private sealed interface SeedFailure<out R> {
        val seed: Long

        class Result<R>(override val seed: Long, val value: R) : SeedFailure<R>

        class Thrown(override val seed: Long, val error: Throwable) : SeedFailure<Nothing>
    }

    private fun isJacocoInstrumented(): Boolean =
        listOf(BoxReader::class.java, TerminalKeyboardModel::class.java).any { type ->
            type.declaredFields.any { it.name == "\$jacocoData" } ||
                type.declaredMethods.any { it.name == "\$jacocoInit" }
        }

    /**
     * Runs [evaluate] for every seed in `[first, first + count)` across up to [workers] threads.
     * Matches sequential execution's precedence on failures: picks the lowest failing seed,
     * returning its result or rethrowing its thrown error (or returning null when all seeds pass).
     * Stops claiming new seeds as soon as any seed fails, and runs directly on the calling thread
     * when `count == 1` or `workers <= 1`.
     */
    private fun <R> runSeeds(
        first: Long,
        count: Int,
        workers: Int,
        evaluate: (Long) -> R?,
    ): Pair<Long, R>? {
        require(count >= 0) { "count must be non-negative: $count" }
        if (count == 0) return null
        require(first <= Long.MAX_VALUE - (count - 1)) { "Invalid range of keyboard seeds" }
        val threadCount = minOf(count, workers.coerceAtLeast(1))
        if (threadCount == 1) {
            for (offset in 0 until count) {
                val seed = first + offset
                val result = evaluate(seed)
                if (result != null) return seed to result
            }
            return null
        }

        val nextOffset = AtomicLong(0L)
        val firstFailure = AtomicReference<SeedFailure<R>?>(null)

        fun recordFailure(candidate: SeedFailure<R>) {
            while (true) {
                val current = firstFailure.get()
                if (current != null && current.seed <= candidate.seed) return
                if (firstFailure.compareAndSet(current, candidate)) return
            }
        }

        val workerIndex = AtomicInteger(1)
        val pool =
            Executors.newFixedThreadPool(threadCount) { task ->
                Thread(task, "keyboard-seeds-${workerIndex.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }

        var primaryError: Throwable? = null
        try {
            val futures =
                List(threadCount) {
                    pool.submit {
                        while (
                            firstFailure.get() == null && !Thread.currentThread().isInterrupted
                        ) {
                            val offset = nextOffset.getAndIncrement()
                            if (offset >= count) break
                            val seed = first + offset
                            try {
                                val result = evaluate(seed)
                                if (result != null) {
                                    recordFailure(SeedFailure.Result(seed, result))
                                    break
                                }
                            } catch (error: Throwable) {
                                if (error is InterruptedException) {
                                    Thread.currentThread().interrupt()
                                }
                                recordFailure(SeedFailure.Thrown(seed, error))
                                break
                            }
                        }
                    }
                }
            for (future in futures) {
                try {
                    future.get(30, TimeUnit.MINUTES)
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
            }
        } catch (error: Throwable) {
            primaryError = error
            throw error
        } finally {
            if (primaryError == null) {
                pool.shutdown()
            } else {
                pool.shutdownNow()
            }
            val terminated =
                try {
                    pool.awaitTermination(30, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    pool.shutdownNow()
                    Thread.currentThread().interrupt()
                    false
                }
            if (!terminated) {
                pool.shutdownNow()
                if (primaryError == null) {
                    throw IllegalStateException(
                        "Keyboard seed workers did not stop within 30 seconds",
                    )
                }
            }
        }

        return when (val failure = firstFailure.get()) {
            null -> null
            is SeedFailure.Result -> failure.seed to failure.value
            is SeedFailure.Thrown -> throw failure.error
        }
    }

    @Test
    fun parallelSeedRunnerChecksEverySeedOnceAndRunsSingleSeedOnCallerThread() {
        assertNull(runSeeds<Unit>(first = 1L, count = 0, workers = 4) { fail("should not run") })

        val caller = Thread.currentThread()
        var singleThread: Thread? = null
        assertNull(
            runSeeds(first = 42L, count = 1, workers = 4) { seed ->
                assertEquals(42L, seed)
                singleThread = Thread.currentThread()
                null
            },
        )
        assertSame(caller, singleThread)

        val seen = ConcurrentHashMap<Long, AtomicInteger>()
        assertNull(
            runSeeds(first = 100L, count = 64, workers = 4) { seed ->
                seen.computeIfAbsent(seed) { AtomicInteger(0) }.incrementAndGet()
                null
            },
        )
        assertEquals((100L until 164L).toSet(), seen.keys)
        assertTrue(seen.values.all { it.get() == 1 })
    }

    private fun awaitWorkerIdle(ready: CountDownLatch, worker: AtomicReference<Thread>) {
        assertTrue(ready.await(10, TimeUnit.SECONDS))
        val thread = worker.get()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (thread.state != Thread.State.WAITING && thread.state != Thread.State.TERMINATED) {
            assertTrue("worker did not finish within 10 seconds", System.nanoTime() < deadline)
            Thread.yield()
        }
    }

    @Test
    fun parallelSeedRunnerReportsLowestFailingSeedAndStopsClaimingNewSeeds() {
        val seed10Started = CountDownLatch(1)
        val seed11Ready = CountDownLatch(1)
        val seed12Started = CountDownLatch(1)
        val worker11 = AtomicReference<Thread>()
        val claimed = AtomicInteger(0)

        val failure =
            runSeeds(first = 10L, count = 10_000, workers = 3) { seed ->
                claimed.incrementAndGet()
                when (seed) {
                    10L -> {
                        seed10Started.countDown()
                        assertTrue(seed12Started.await(10, TimeUnit.SECONDS))
                        awaitWorkerIdle(seed11Ready, worker11)
                        "failed-10"
                    }
                    11L -> {
                        worker11.set(Thread.currentThread())
                        assertTrue(seed10Started.await(10, TimeUnit.SECONDS))
                        assertTrue(seed12Started.await(10, TimeUnit.SECONDS))
                        seed11Ready.countDown()
                        "failed-11"
                    }
                    12L -> {
                        seed12Started.countDown()
                        awaitWorkerIdle(seed11Ready, worker11)
                        null
                    }
                    else -> null
                }
            }

        assertEquals(10L to "failed-10", failure)
        assertEquals(3, claimed.get())
    }

    @Test
    fun parallelSeedRunnerRethrowsLowestThrownErrorWithoutSwallowing() {
        val seed20Started = CountDownLatch(1)
        val seed21Ready = CountDownLatch(1)
        val seed22Started = CountDownLatch(1)
        val worker21 = AtomicReference<Thread>()
        val claimed = AtomicInteger(0)
        val error20 = AssertionError("seed 20 failed")
        val error21 = AssertionError("seed 21 failed")

        val caught =
            try {
                runSeeds<Unit>(first = 20L, count = 10_000, workers = 3) { seed ->
                    claimed.incrementAndGet()
                    when (seed) {
                        20L -> {
                            seed20Started.countDown()
                            assertTrue(seed22Started.await(10, TimeUnit.SECONDS))
                            awaitWorkerIdle(seed21Ready, worker21)
                            throw error20
                        }
                        21L -> {
                            worker21.set(Thread.currentThread())
                            assertTrue(seed20Started.await(10, TimeUnit.SECONDS))
                            assertTrue(seed22Started.await(10, TimeUnit.SECONDS))
                            seed21Ready.countDown()
                            throw error21
                        }
                        22L -> {
                            seed22Started.countDown()
                            awaitWorkerIdle(seed21Ready, worker21)
                            null
                        }
                        else -> null
                    }
                }
                null
            } catch (error: AssertionError) {
                error
            }

        assertSame(error20, caught)
        assertEquals(3, claimed.get())
    }

    @Test
    fun adversarialSequencesKeepTheInvariants() {
        // The launcher chooses the nightly's first seed before Gradle runs. Replay a failing seed
        // with
        // TNTMUX_KEYBOARD_SEEDS=<seed> scripts/dev/test.py KeyboardModelTiersTest.
        val first = System.getProperty("tntmux.keyboardSeed")?.toLong() ?: 1L
        val count = System.getProperty("tntmux.keyboardSeedCount")?.toInt() ?: 400
        require(count > 0 && first <= Long.MAX_VALUE - count) { "Invalid range of keyboard seeds" }
        println("keyboard seeds: $first to ${first + count - 1}")
        // JaCoCo updates shared static boolean[] probe arrays on every basic block, so running
        // multiple threads in one instrumented JVM causes severe cache-line false sharing and slows
        // the seed loop down. Parallelize when uninstrumented (for example, `testDebugUnitTest`).
        val workers =
            if (isJacocoInstrumented()) 1
            else Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val failure =
            runSeeds(first, count, workers) { seed ->
                try {
                    val steps = KeyboardSequences.generate(seed, length = 60)
                    val violation = KeyboardSequences.failure(seed, steps) ?: return@runSeeds null
                    AdversarialFailure(steps, violation)
                } catch (error: Throwable) {
                    error.addSuppressed(IllegalStateException("while running keyboard seed $seed"))
                    throw error
                }
            }
        if (failure != null) {
            val (seed, details) = failure
            val shortest =
                KeyboardSequences.shrink(seed, details.steps, details.violation.invariant)
            fail(
                "seed $seed: ${details.violation.message}\n" +
                    "shortened to ${shortest.size} steps: $shortest",
            )
        }
    }
}

/**
 * Random keyboard sequences from a grammar of realistic calls (docs/keyboard.md, "Model tiers"),
 * and their shrinking.
 */
object KeyboardSequences {
    private val words =
        listOf("ls", "echo", "hello", "becuase", "git", "status", "雪", "😀", "a b", "x", "Q")
    // Gestures lifted, the echo arrived, then the checks: one after the change, a second unchanged
    // to drop words that never
    // echoed, and the line taken a second later.
    private val ending =
        listOf(
            KeyboardStep.EndBatch,
            KeyboardStep.EndBatch,
            KeyboardStep.EndBatch,
            Select(0, 0),
            KeyboardStep.CatchUp,
            KeyboardStep.Settle,
            KeyboardStep.Settle,
            KeyboardStep.Settle,
        )
    // A keyboard's word never spans a space or a line break.
    private val wordEnds = charArrayOf(' ', '\n', '\r')
    private val marks = listOf("é", "😮‍💨", "❤️", "\uD83D")

    /**
     * [seed]'s program (chosen with `java.util.Random(seed * 31 + 7)`): a shell, mostly, taking
     * bracketed pastes or not, and sometimes a modal editor, a slow link, a noisy screen, a wrapped
     * line, or a program's own input box read through its plugin.
     */
    fun program(seed: Long): KeyboardProgram {
        val random = Random(seed * 31 + 7)
        return when (random.nextInt(10)) {
            0 -> ModalProgram(initial = "vi mode")
            1 -> SlowEcho(ReadlineProgram(initial = "slow"), lag = 1 + random.nextInt(3), random)
            2 ->
                NoisyScreen(
                    if (random.nextBoolean()) ReadlineProgram(initial = "noisy")
                    else SlowEcho(ReadlineProgram(initial = "noisy"), lag = 2, random),
                )
            3 ->
                WrappedScreen(
                    if (random.nextBoolean()) ReadlineProgram(initial = "wrapped")
                    else SlowEcho(ReadlineProgram(initial = "wrapped"), lag = 2, random),
                    width = 6 + random.nextInt(10),
                )
            4 ->
                FramedScreen(
                    ReadlineProgram(prompt = "", initial = "framed"),
                    columns = 15 + random.nextInt(16),
                    Framed.entries[random.nextInt(Framed.entries.size)],
                    reads = true,
                )
            else ->
                ReadlineProgram(
                    initial =
                        listOf("", "echo one", "git status", "雪 😀")
                            .random(random.asKotlinRandom()),
                    bracketedPaste = random.nextBoolean(),
                )
        }
    }

    /**
     * [length] gestures for [seed], generated against a simulation as they run, so positions follow
     * the editor.
     */
    fun generate(seed: Long, length: Int): List<KeyboardStep> {
        val random = Random(seed)
        val sim = KeyboardSimulation(program(seed))
        val steps = mutableListOf<KeyboardStep>()
        repeat(length) {
            for (step in gesture(random, sim)) {
                steps += step
                try {
                    sim.run(step)
                } catch (_: KeyboardViolation) {
                    return steps
                }
            }
        }
        return steps
    }

    /** The first invariant [steps] break on [seed]'s program, if any. */
    fun failure(seed: Long, steps: List<KeyboardStep>): KeyboardViolation? {
        val sim = KeyboardSimulation(program(seed))
        try {
            sim.runAll(steps)
            // Settled at the end, with any gesture lifted, the line converges.
            sim.runAll(ending)
            sim.checkSettledLine()
        } catch (violation: KeyboardViolation) {
            return violation
        }
        // Nothing is invented (invariant 5): the same steps give the same bytes.
        val again = KeyboardSimulation(program(seed))
        again.runAll(steps)
        again.runAll(ending)
        if (again.sent.toString() != sim.sent.toString())
            return KeyboardViolation(
                "5 nothing is invented",
                steps.size,
                "a replay sent other bytes",
            )
        return null
    }

    /** [steps] cut down, while they still break [invariant]: whole chunks, then single steps. */
    fun shrink(seed: Long, steps: List<KeyboardStep>, invariant: String): List<KeyboardStep> {
        var current = steps
        var chunk = current.size / 2
        while (chunk >= 1) {
            var start = 0
            var cut = false
            while (start < current.size) {
                val candidate =
                    current.subList(0, start) +
                        current.subList(minOf(current.size, start + chunk), current.size)
                if (failure(seed, candidate)?.invariant == invariant) {
                    current = candidate
                    cut = true
                } else {
                    start += chunk
                }
            }
            if (!cut) chunk /= 2
        }
        return current
    }

    private fun gesture(random: Random, sim: KeyboardSimulation): List<KeyboardStep> {
        val text = sim.editorText
        val end = text.length
        fun word() =
            if (random.nextInt(12) == 0) marks.random(random.asKotlinRandom())
            else words.random(random.asKotlinRandom())
        fun position() = random.nextInt(end + 5) - 2
        val steps =
            when (random.nextInt(32)) {
                0,
                1,
                2 -> listOf(Commit(word().take(1)))
                3,
                4 -> listOf(Commit(if (random.nextBoolean()) " " + word() else word()))
                5,
                6 -> {
                    val target = word()
                    val prefixes =
                        (1..target.length)
                            .map { target.take(it) }
                            .filter { it.isNotEmpty() && !Character.isHighSurrogate(it.last()) }
                    prefixes.map { Compose(it) } +
                        when (random.nextInt(4)) {
                            0 -> listOf(Commit("$target "))
                            1 -> listOf(KeyboardStep.Finish)
                            2 -> listOf(Commit(target))
                            else -> emptyList()
                        }
                }
                7 -> {
                    // Autocorrect: the last word re-opened, then its correction committed over it,
                    // in a batch.
                    val start = text.lastIndexOfAny(wordEnds) + 1
                    listOf(
                        KeyboardStep.BeginBatch,
                        KeyboardStep.Region(start, end),
                        Commit(word() + " "),
                        KeyboardStep.EndBatch,
                    )
                }
                8 -> listOf(KeyboardStep.Replace(text.lastIndexOfAny(wordEnds) + 1, end, word()))
                9,
                10 -> listOf(Delete(1 + random.nextInt(3), if (random.nextInt(8) == 0) 1 else 0))
                11 -> listOf(KeyboardStep.DeletePoints(random.nextInt(3), random.nextInt(2)))
                12,
                13 -> listOf(Key(KeyName.DEL), Key(KeyName.DEL, down = false))
                14 -> listOf(Delete(0, 0))
                15 -> {
                    val start = random.nextInt(end + 1)
                    listOf(Select(start, end), Select(end, end), Delete(end - start, 0))
                }
                16,
                17 -> position().let { listOf(Select(it, it)) }
                18 -> listOf(Select(position(), position()))
                19 ->
                    listOf(Key(KeyName.ENTER), Key(KeyName.ENTER, down = false)) +
                        if (random.nextBoolean()) listOf(Commit(word())) else emptyList()
                20 -> listOf(Key(KeyName.SHIFT), Key(KeyName.SHIFT, down = false))
                21 -> listOf(KeyboardStep.Restart)
                22 ->
                    listOf(
                        KeyboardStep.Bypass(
                            listOf(
                                    "a",
                                    "\u001b[D",
                                    "\u001b[C",
                                    "\u0003",
                                    "\u0015",
                                    "\u0017",
                                    "\r",
                                    "\u007f",
                                )
                                .random(random.asKotlinRandom()),
                        ),
                    )
                23 ->
                    listOf(KeyboardStep.Sticky) +
                        when (random.nextInt(4)) {
                            0 -> listOf(Commit("c"))
                            1 -> listOf(Key(KeyName.LETTER), Key(KeyName.LETTER, down = false))
                            2 -> listOf(Compose("c"))
                            // Let go before its key.
                            else -> listOf(KeyboardStep.Sticky)
                        }
                24,
                25 -> listOf(KeyboardStep.Settle)
                26 ->
                    listOf(
                        if (random.nextInt(3) == 0) KeyboardStep.SettleAfterLimit
                        else KeyboardStep.Settle,
                    )
                27 -> listOf(KeyboardStep.CatchUp)
                // Noise with a prompt marker would be the generic markers' limit (docs/keyboard.md,
                // "Checking the line"),
                // not the model's.
                28 ->
                    listOf(
                        KeyboardStep.Noise(
                            listOf("12:00 ", "[1]+ Done ", "x").random(random.asKotlinRandom()),
                        ),
                    )
                29 -> listOf(KeyboardStep.Monitor)
                30 -> listOf(Commit(if (random.nextBoolean()) "x".repeat(4096) else "a\nb"))
                else -> listOf(Commit(word(), cursor = random.nextInt(3) - 1))
            }
        // Mutations: a gesture in a batch, its calls reordered inside it, or a call twice.
        return when (random.nextInt(10)) {
            0 -> listOf(KeyboardStep.BeginBatch) + steps + KeyboardStep.EndBatch
            1 ->
                listOf(KeyboardStep.BeginBatch) +
                    steps.shuffled(random.asKotlinRandom()) +
                    KeyboardStep.EndBatch
            2 -> steps + steps.takeLast(1)
            else -> steps
        }
    }
}

private fun String.dropLastCodePoint(): String =
    if (isEmpty()) this else substring(0, offsetByCodePoints(length, -1))
