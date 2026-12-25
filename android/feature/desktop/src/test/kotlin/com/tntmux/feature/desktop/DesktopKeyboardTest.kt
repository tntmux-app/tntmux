package com.tntmux.feature.desktop

import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.key
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.test.bottom
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.height
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.left
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.right
import androidx.compose.ui.test.top
import androidx.compose.ui.test.width
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.key
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.testing.FakeOutbound
import com.tntmux.core.testing.writeOutput
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.programs.PaneFacts
import com.tntmux.terminal.gl.TerminalGlFill
import com.tntmux.terminal.gl.TerminalGlPreview
import com.tntmux.terminal.termlib.awaitInputForTesting
import com.tntmux.terminal.termlib.batchForTesting
import com.tntmux.terminal.termlib.chromeForTesting
import com.tntmux.terminal.termlib.cursorForTesting
import com.tntmux.terminal.termlib.fullEditorForTesting
import com.tntmux.terminal.termlib.keyHandlersForTesting
import com.tntmux.terminal.termlib.previewForTesting
import com.tntmux.terminal.termlib.softKeyboardAllowedForTesting
import com.tntmux.terminal.termlib.softKeyboardShowsForTesting
import com.tntmux.terminal.termlib.visibleTextForTesting
import com.tntmux.terminal.termlib.watchedLineForTesting
import java.time.Duration
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowInputMethodManager

/** Real Compose semantics/actions on one pinned, offline local Android runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class DesktopKeyboardTest : DesktopComposeHostTest() {
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theFocusedPaneReceivesHardwareAndImeInputWithoutAKeyboardRequest() = keyboard {
        assertEquals(false, allowed())
        key(android.view.KeyEvent.KEYCODE_X)
        compose.waitUntil(2_000) {
            shadowOf(Looper.getMainLooper()).idle()
            typed("a") == "x"
        }
        compose.runOnUiThread {
            assertTrue(
                textEditor()!!.onCreateInputConnection(EditorInfo())!!.commitText("雪", 1),
            )
        }
        compose.waitUntil(2_000) {
            shadowOf(Looper.getMainLooper()).idle()
            typed("a") == "x雪"
        }
        assertEquals("", typed("b"))
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theImeCorrectsAComposingWordAndKeepsItsEchoAtTheCursor() = keyboard {
        suggestions(true)
        output("\r\u001b[K", cursor().first to 0)
        val info = EditorInfo()
        val connection = compose.runOnUiThread {
            textEditor()!!.onCreateInputConnection(info)!!
        }
        assertEquals(EditorInfo.TYPE_CLASS_TEXT, info.inputType)
        compose.runOnUiThread {
            assertTrue(connection.setComposingText("teh", 1))
            assertTrue(connection.commitText("the ", 1))
        }
        compose.waitUntil(2_000) {
            shadowOf(Looper.getMainLooper()).idle()
            typed("a") == "teh\u007f\u007fhe "
        }
        compose.runOnUiThread {
            assertTrue(connection.setComposingText("ls", 1))
            assertTrue(connection.commitText("ls ", 1))
        }
        compose.waitUntil(2_000) {
            shadowOf(Looper.getMainLooper()).idle()
            typed("a") == "teh\u007f\u007fhe ls "
        }
        fun context() = compose.runOnUiThread {
            connection.getTextBeforeCursor(20, 0).toString()
        }
        val (row, column) = cursor()
        output("the ls ", row to column + 7)
        assertEquals("the ls ", context())
        // A word being composed is on the line too: paused, its echo ends the line, and the
        // words before it stay the
        // IME's, so the word goes on from where it is.
        compose.runOnUiThread { assertTrue(connection.setComposingText("qu", 1)) }
        output("qu", row to column + 9)
        assertEquals("the ls qu", context())
        compose.runOnUiThread {
            assertTrue(connection.setComposingText("qui", 1))
            assertTrue(connection.commitText("quick ", 1))
        }
        compose.waitUntil(2_000) {
            shadowOf(Looper.getMainLooper()).idle()
            typed("a") == "teh\u007f\u007fhe ls quick "
        }
        output("ick ", row to column + 13)
        assertEquals("the ls quick ", context())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theImeKeepsAnInsertionPointAtTheTerminalsCursorWhenItDeletes() = keyboard {
        val connection = typeCommand("the ls quick ")
        fun context() = compose.runOnUiThread { connection.getTextBeforeCursor(20, 0).toString() }
        fun selection() = compose.runOnUiThread {
            connection.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)!!.let {
                it.selectionStart to it.selectionEnd
            }
        }
        compose.runOnUiThread { assertTrue(connection.setSelection(11, 11)) }
        assertEquals(13 to 13, selection())
        assertEquals("the ls quick ", context())
        compose.runOnUiThread { assertTrue(connection.deleteSurroundingText(1, 0)) }
        typesNext("\u007f")
        compose.runOnUiThread {
            assertTrue(connection.setSelection(0, 0))
            assertTrue(
                connection.sendKeyEvent(
                    android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN,
                        android.view.KeyEvent.KEYCODE_DEL,
                    ),
                ),
            )
            connection.sendKeyEvent(
                android.view.KeyEvent(
                    android.view.KeyEvent.ACTION_UP,
                    android.view.KeyEvent.KEYCODE_DEL,
                ),
            )
            assertTrue(connection.commitText("k ", 1))
        }
        typesNext("\u007fk ")
        assertEquals("the ls quick ", context())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theImeReplacesAReopenedWordOrSelectedRangeAtTheCursor() = keyboard {
        val connection = typeCommand("the ls quick ")
        fun context() = compose.runOnUiThread { connection.getTextBeforeCursor(20, 0).toString() }
        fun selection() = compose.runOnUiThread {
            connection.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)!!.let {
                it.selectionStart to it.selectionEnd
            }
        }
        compose.runOnUiThread {
            assertTrue(connection.setComposingRegion(7, 12))
            assertTrue(connection.setComposingText("quack", 1))
            assertTrue(connection.commitText("quack", 1))
        }
        typesNext("\u007f\u007f\u007f\u007fack ")
        // A move inside a re-opened word is kept at the end too, and sends nothing.
        compose.runOnUiThread {
            assertTrue(connection.setComposingRegion(7, 12))
            assertTrue(connection.setSelection(10, 10))
        }
        assertEquals(13 to 13, selection())
        compose.runOnUiThread { assertTrue(connection.commitText("quack", 1)) }
        // A range the IME selects stays its own, and its Backspace deletes the range:
        // Backspaces back to its start, the
        // rest typed again.
        compose.runOnUiThread { assertTrue(connection.setSelection(9, 13)) }
        assertEquals(9 to 13, selection())
        compose.runOnUiThread {
            assertTrue(
                connection.sendKeyEvent(
                    android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN,
                        android.view.KeyEvent.KEYCODE_DEL,
                    ),
                ),
            )
            connection.sendKeyEvent(
                android.view.KeyEvent(
                    android.view.KeyEvent.ACTION_UP,
                    android.view.KeyEvent.KEYCODE_DEL,
                ),
            )
            assertTrue(connection.commitText("ack ", 1))
        }
        typesNext("\u007f\u007f\u007f\u007fack ")
        // Back at the end, a word it re-opens is the composition, already on the line: only
        // what differs goes out.
        compose.runOnUiThread {
            assertTrue(connection.setSelection(13, 13))
            assertTrue(connection.setComposingRegion(7, 13))
            assertTrue(connection.setComposingText("quick", 1))
            assertTrue(connection.commitText("quick ", 1))
        }
        typesNext("\u007f\u007f\u007f\u007fick ")
        output("\r\n", cursor().first + 1 to 0)
        compose.waitUntil(2_000) {
            frame()
            context() == ""
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aFreshEditorExposesOnlyTheCommandAndSendsBackspacesForItsText() = keyboard {
        suggestions(true)
        output("\u001b[H\u001b[2J", 0 to 0)
        val row = cursor().first
        val composing = compose.runOnUiThread {
            textEditor()!!.onCreateInputConnection(EditorInfo())!!
        }
        compose.runOnUiThread { assertTrue(composing.commitText("pwd", 1)) }
        typesNext("pwd")
        output("pwd\r\n", row + 1 to 0)
        output("\u001b]133;A\u0007host:~ \u001b]133;B\u0007echo hi", row + 1 to 14)
        // After the keyboard's input, the line settles once it has been unchanged a second: the
        // check after a change may
        // show the screen before the input's echo.
        idle(1_400)
        val fresh = EditorInfo()
        val line = compose.runOnUiThread { textEditor()!!.onCreateInputConnection(fresh)!! }
        fun before() = compose.runOnUiThread { line.getTextBeforeCursor(40, 0).toString() }
        assertEquals(7 to 7, fresh.initialSelStart to fresh.initialSelEnd)
        assertEquals(
            "echo hi",
            androidx.core.view.inputmethod.EditorInfoCompat.getInitialTextBeforeCursor(
                    fresh,
                    40,
                    0,
                )
                .toString(),
        )
        compose.runOnUiThread {
            assertTrue(line.setSelection(5, 7))
            // The gesture's preview is a range, so it stays the IME's.
            assertEquals(
                5 to 7,
                line.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)!!.let {
                    it.selectionStart to it.selectionEnd
                },
            )
            assertTrue(line.setSelection(7, 7))
            assertTrue(line.deleteSurroundingText(2, 0))
        }
        typesNext("\u007f\u007f")
        assertEquals("echo ", before())
        // Its Backspace key deletes a character there too. (At the end its keys are the
        // terminal's, which takes no key-up.)
        compose.runOnUiThread {
            assertTrue(
                line.sendKeyEvent(
                    android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN,
                        android.view.KeyEvent.KEYCODE_DEL,
                    ),
                ),
            )
            line.sendKeyEvent(
                android.view.KeyEvent(
                    android.view.KeyEvent.ACTION_UP,
                    android.view.KeyEvent.KEYCODE_DEL,
                ),
            )
        }
        typesNext("\u007f")
        assertEquals("echo", before())
        // Not with a modifier, a sticky Shift say: that's another key to the terminal, and the
        // editor lets the line go.
        compose.runOnUiThread {
            engine.toggleModifier(TerminalModifier.SHIFT, lock = false)
            assertTrue(
                line.sendKeyEvent(
                    android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN,
                        android.view.KeyEvent.KEYCODE_DEL,
                    ),
                ),
            )
            line.sendKeyEvent(
                android.view.KeyEvent(
                    android.view.KeyEvent.ACTION_UP,
                    android.view.KeyEvent.KEYCODE_DEL,
                ),
            )
        }
        typesNext("\u001b[127;2u")
        assertEquals("", before())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aRecalledCommandSupportsCodePointDeletionAndRejectsOversizeEdits() = keyboard {
        val line = editorAt("echo")
        fun before() = compose.runOnUiThread { line.getTextBeforeCursor(40, 0).toString() }
        output("\r$ ls -la\u001b[K", 0 to 8)
        compose.waitUntil(2_000) {
            frame()
            before() == "ls -la"
        }
        // A character is one Backspace, a surrogate pair included, whichever way the IME counts
        // it.
        compose.runOnUiThread {
            assertTrue(line.commitText("\ud83d\ude00", 1))
            assertTrue(line.deleteSurroundingText(2, 0))
        }
        typesNext("\ud83d\ude00\u007f")
        compose.runOnUiThread {
            assertTrue(line.commitText("\ud83d\ude00", 1))
            assertTrue(line.deleteSurroundingTextInCodePoints(1, 0))
        }
        typesNext("\ud83d\ude00\u007f")
        // Composing and replacement edits past the 4 KiB bound are refused (oversized commits
        // route through paste instead).
        compose.runOnUiThread {
            val tooLong = "x".repeat(4 * 1024 + 1)
            assertFalse(line.setComposingText(tooLong, 1))
            assertFalse(line.replaceText(0, 0, tooLong, 1, null))
        }
        assertEquals("ls -la", before())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun afterBypassedInputTheEditorWaitsForEchoAndAccumulatesTheChangedLine() = keyboard {
        val line = editorAt("ls -la")
        fun before() = compose.runOnUiThread { line.getTextBeforeCursor(40, 0).toString() }
        compose.runOnUiThread { view.glView.endComposition() }
        assertEquals("", before())
        idle(900)
        assertEquals("", before())
        compose.waitUntil(2_000) {
            frame()
            before() == "ls -la"
        }
        output(" -h", 0 to 11)
        compose.waitUntil(2_000) {
            frame()
            before() == "ls -la -h"
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun deletingBeforeACompositionKeepsItAndARestartWaitsForEcho() = keyboard {
        val line = editorAt("ls -la -h")
        fun before() = compose.runOnUiThread { line.getTextBeforeCursor(40, 0).toString() }
        compose.runOnUiThread {
            assertTrue(line.setComposingText("xy", 1))
            assertTrue(line.deleteSurroundingText(1, 0))
        }
        typesNext("xy\u007f\u007f\u007fxy")
        compose.runOnUiThread { assertTrue(line.commitText("xy", 1)) }
        assertEquals("ls -la -xy", before())
        assertEquals(expected, typed("a"))
        // Holding the IME's own text, it restarts, and a fresh editor starts empty, not with
        // the line before the input's
        // echo, until the output settles: then it holds the command as the terminal shows it.
        compose.runOnUiThread { view.glView.endComposition() }
        val restarted = EditorInfo()
        val again = compose.runOnUiThread {
            textEditor()!!.onCreateInputConnection(restarted)!!
        }
        // The platform closes the connection it replaced: the checks stay with the new one.
        compose.runOnUiThread { line.closeConnection() }
        assertEquals(0 to 0, restarted.initialSelStart to restarted.initialSelEnd)
        idle(1_000)
        compose.waitUntil(2_000) {
            frame()
            compose.runOnUiThread { again.getTextBeforeCursor(40, 0).toString() } == "ls -la -h"
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aStickyShortcutClearsImeContextUntilThePaneRetakesFocus() = keyboard {
        editorAt("ls -la -h")
        compose.runOnUiThread {
            engine.toggleModifier(TerminalModifier.CTRL, lock = false)
            view.glView.syncShortcutInput()
        }
        frame()
        compose.runOnUiThread {
            for (action in
                listOf(
                    android.view.KeyEvent.ACTION_DOWN,
                    android.view.KeyEvent.ACTION_UP,
                )) textEditor()!!.dispatchKeyEvent(
                android.view.KeyEvent(action, android.view.KeyEvent.KEYCODE_W),
            )
        }
        typesNext("\u0017")
        assertEquals("", held())
        // An editor in a new view starts settled: the line's state went with the old view, when
        // nobody took keys.
        tap(view, 200f, 280f)
        compose.waitUntil(2_000) {
            frame()
            f.repo.saved.focusedTileId == null
        }
        compose.runOnUiThread { f.owner.focus("a") }
        compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idle() }
        assertEquals("ls -la -h", held())
        idle(1_000)
        compose.waitUntil(2_000) {
            frame()
            held() == "ls -la -h"
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aConnectionSupersededBeforeUseResumesWatchingWhenTheKeyboardUsesIt() = keyboard {
        editorAt("ls -la -h")
        val own = compose.runOnUiThread {
            textEditor()!!.onCreateInputConnection(EditorInfo())!!
        }
        fun own() = compose.runOnUiThread { own.getTextBeforeCursor(40, 0).toString() }
        compose.runOnUiThread { textEditor()!!.onCreateInputConnection(EditorInfo()) }
        output(" -l", 0 to 14)
        assertEquals("ls -la -h", own())
        compose.runOnUiThread { assertTrue(own.finishComposingText()) }
        idle(1_000)
        compose.waitUntil(2_000) {
            frame()
            own() == "ls -la -h -l"
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun anEditorReadsDisplayWrappedCommandsWithoutSendingInput() = keyboard {
        suggestions(true)
        val columns = compose.runOnUiThread { engine.emulator.value!!.dimensions.columns }
        // A display-only wrap must not empty or truncate the context read by a fresh keyboard.
        // These outputs pass through the real emulator, snapshot watcher, and Android
        // `InputConnection`.
        val sentBeforeWrap = typed("a")
        for (tail in listOf("", "lo", "lo world")) {
            val prefix = "x".repeat(columns - 5)
            output(
                "\u001b[H\u001b[2J$ " +
                    prefix +
                    "hel" +
                    tail +
                    (if (tail.isEmpty()) "z\b" else "") +
                    "\u001b[K",
                1 to tail.length,
            )
            idle(1_400)
            assertEquals(prefix + "hel" + tail, held())
        }
        assertEquals("context changes send no input", sentBeforeWrap, typed("a"))
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aProgramRedrawingWordsOnSeparateRowsDropsTheImeContext() = keyboard {
        suggestions(true)
        output("\u001b[H\u001b[2J> aaaa bbbb cccc", 0 to 16)
        idle(1_400)
        val ink = compose.runOnUiThread {
            textEditor()!!.onCreateInputConnection(EditorInfo())!!
        }
        fun inkContext() = compose.runOnUiThread { ink.getTextBeforeCursor(40, 0).toString() }
        assertEquals("aaaa bbbb cccc", inkContext())
        compose.runOnUiThread { assertTrue(ink.commitText(" word1", 1)) }
        typesNext(" word1")
        output("\u001b[?25l\r\u001b[2K> aaaa bbbb cccc\r\n\u001b[2K  word1\u001b[?25h", 1 to 7)
        compose.waitUntil(3_000) {
            frame()
            inkContext() != "aaaa bbbb cccc word1"
        }
        assertEquals("dropped at the first check", "", inkContext())
        compose.runOnUiThread { assertTrue(ink.commitText(" word2", 1)) }
        typesNext(" word2")
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun promptMarkersSelectTheCursorRowAndAChangingPromptSettlesWithinThreeSeconds() = keyboard {
        suggestions(true)
        val columns = compose.runOnUiThread { engine.emulator.value!!.dimensions.columns }
        output("\u001b[H\u001b[2Jout% " + "-".repeat(columns - 5) + "host% ls", 1 to 8)
        compose.waitUntil(2_000) {
            frame()
            held() == "ls"
        }
        // After input, a line that keeps changing (a clock before the prompt, say, here every
        // 400 ms) holds the checks off
        // three seconds at most: then it settles once quiet 300 ms, by when the input's echo
        // has begun.
        val changingLineStarted = compose.runOnUiThread {
            view.glView.endComposition()
            SystemClock.uptimeMillis()
        }
        for (tick in 0 until 8) {
            val clock = "1".repeat(1 + tick % 2) + " "
            compose.runOnUiThread {
                engine.emulator.value!!.batchForTesting {
                    writeInput("\r${clock}host% ls\u001b[K".toByteArray())
                }
                // Let the watcher observe this snapshot before advancing the clock.
                shadowOf(Looper.getMainLooper()).idle()
            }
            assertEquals(1 to clock.length + 8, cursor())
            idle(400)
            if (tick < 7) assertEquals("held off at ${400 * tick + 400} ms", "", held())
        }
        assertEquals(
            3_200L,
            compose.runOnUiThread { SystemClock.uptimeMillis() } - changingLineStarted,
        )
        assertEquals("settled by 3,200 ms", "ls", held())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun restartingTheLineWatchUnderAStickyModifierStillSettlesTheCommand() = keyboard {
        editorAt("ls")
        compose.runOnUiThread { view.glView.endComposition() }
        compose.runOnUiThread {
            engine.toggleModifier(TerminalModifier.CTRL, lock = false)
            view.glView.syncShortcutInput()
        }
        frame()
        compose.runOnUiThread { textEditor()!!.onCreateInputConnection(EditorInfo()) }
        runBlocking {
            assertTrue(f.owner.settings.update { it.copy(keyboardSuggestions = false) }.await())
        }
        frame()
        runBlocking {
            assertTrue(f.owner.settings.update { it.copy(keyboardSuggestions = true) }.await())
        }
        frame()
        idle(1_100)
        compose.runOnUiThread {
            engine.toggleModifier(TerminalModifier.CTRL, lock = false)
            view.glView.syncShortcutInput()
        }
        frame()
        assertEquals("ls", held())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun hardwareInputClearsImeContextUntilTheLineSettles() = keyboard {
        editorAt("ls")
        key(android.view.KeyEvent.KEYCODE_A)
        typesNext("a")
        assertEquals("", held())
        idle(1_100)
        assertEquals("ls", held())
        key(android.view.KeyEvent.KEYCODE_VOLUME_UP)
        assertEquals("", held())
        idle(1_100)
        assertEquals("ls", held())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun multilineImeTextUsesBracketedPasteWhileTheTerminalAcceptsIt() = keyboard {
        suggestions(true)
        val terminalA = f.raw.connections.first { it.snapshots.first().sessionId == 42uL }
        fun outbound() =
            terminalA.outbound.joinToString("") {
                when (it) {
                    is FakeOutbound.Keys -> it.bytes.decodeToString()
                    is FakeOutbound.Paste -> "[${it.value.bytes.decodeToString()}]"
                }
            }
        val sentBefore = outbound().length
        val lines = compose.runOnUiThread {
            textEditor()!!.onCreateInputConnection(EditorInfo())!!
        }
        compose.runOnUiThread {
            assertTrue(lines.setComposingText("xy", 1))
            assertTrue(lines.commitText("a\nb", 1))
        }
        typesNext("xy\u007f\u007f")
        compose.waitUntil(2_000) {
            shadowOf(Looper.getMainLooper()).idle()
            terminalA.pastes.isNotEmpty()
        }
        assertEquals("xy\u007f\u007f[a\nb]", outbound().substring(sentBefore))
        assertTrue(terminalA.pastes.single().bracketed)
        runBlocking { engine.writeOutput("\u001b[?2004l".toByteArray()) }
        compose.runOnUiThread { assertTrue(lines.commitText("c\nd", 1)) }
        typesNext("c\rd")
        assertEquals("xy\u007f\u007f[a\nb]c\rd", outbound().substring(sentBefore))
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun plainEditorMultilineAndLargeCommitTextAndFullEditorLargeCommitTextUsePaste() = keyboard {
        // Default plain editor (keyboardSuggestions = false) must route multi-line commitText
        // through bracketed paste (so Claude Code/Codex do not prematurely submit pasted lines)
        // and route >4 KiB commitText through paste instead of dropping it.
        suggestions(false)
        val terminalA = f.raw.connections.first { it.snapshots.first().sessionId == 42uL }
        val plain = compose.runOnUiThread {
            textEditor()!!.onCreateInputConnection(EditorInfo())!!
        }
        // Plain editor multi-line commit clears dummy composing text so finishComposingText() never
        // flushes stale characters, and API 33 3-arg commitText routes the same way.
        compose.runOnUiThread {
            assertTrue(plain.setComposingText("z", 1))
            assertTrue(plain.commitText("line1\nline2", 1, null))
            plain.finishComposingText()
        }
        compose.waitUntil(2_000) {
            shadowOf(Looper.getMainLooper()).idle()
            terminalA.pastes.any { it.bytes.decodeToString() == "line1\nline2" }
        }
        assertTrue(terminalA.pastes.last().bracketed)
        assertEquals("", typed("a"))

        // A bare newline acts as normal input, not a bracketed paste.
        val pastesBeforeNewline = terminalA.pastes.size
        compose.runOnUiThread { assertTrue(plain.commitText("\n", 1)) }
        typesNext("\r")
        assertEquals(pastesBeforeNewline, terminalA.pastes.size)

        // Plain editor context-menu paste and zero-length backspace deletion still work cleanly.
        val clipboard =
            activity.get().getSystemService(android.content.ClipboardManager::class.java)!!
        compose.runOnUiThread {
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("text", "ctx"))
            assertTrue(plain.performContextMenuAction(android.R.id.paste))
            assertTrue(plain.deleteSurroundingText(0, 0))
            assertTrue(plain.deleteSurroundingText(1, 0))
        }
        compose.waitUntil(2_000) {
            shadowOf(Looper.getMainLooper()).idle()
            terminalA.pastes.any { it.bytes.decodeToString() == "ctx" }
        }
        typesNext("\u007f\u007f")

        // When bracketed paste is off (`?2004l`), multi-line plain commits fall back to raw
        // text instead of failing, while >4 KiB commits still route through unbracketed paste.
        runBlocking { engine.writeOutput("\u001b[?2004l".toByteArray()) }
        compose.runOnUiThread { assertTrue(plain.commitText("raw1\nraw2", 1)) }
        typesNext("raw1\rraw2")

        val largePlain = "p".repeat(5_000)
        compose.runOnUiThread { assertTrue(plain.commitText(largePlain, 1)) }
        compose.waitUntil(2_000) {
            shadowOf(Looper.getMainLooper()).idle()
            terminalA.pastes.any { it.bytes.decodeToString() == largePlain }
        }
        assertFalse(terminalA.pastes.last().bracketed)

        // With a sticky shortcut modifier latched, plain multi-line commit does not bracketed-paste
        // even when bracketed paste is active (`?2004h`).
        runBlocking { engine.writeOutput("\u001b[?2004h".toByteArray()) }
        val pastesBeforeShortcut = terminalA.pastes.size
        val typedBeforeShortcut = typed("a").length
        compose.runOnUiThread {
            f.owner
                .controller("a")!!
                .toggleModifier(com.tntmux.core.input.TerminalModifier.CTRL, lock = false)
            assertTrue(plain.commitText("a\nb", 1))
        }
        compose.waitUntil(2_000) {
            shadowOf(Looper.getMainLooper()).idle()
            typed("a").length > typedBeforeShortcut
        }
        assertEquals(pastesBeforeShortcut, terminalA.pastes.size)

        // Full editor (keyboardSuggestions = true) replaces active composition and routes >4 KiB
        // commitText through paste instead of silently returning false.
        suggestions(true)
        val full = compose.runOnUiThread {
            textEditor()!!.onCreateInputConnection(EditorInfo())!!
        }
        val largeFull = "f".repeat(5_000)
        val typedBeforeFull = typed("a").length
        compose.runOnUiThread {
            assertTrue(full.setComposingText("xy", 1))
            assertTrue(full.commitText(largeFull, 1))
        }
        compose.waitUntil(2_000) {
            shadowOf(Looper.getMainLooper()).idle()
            typed("a").substring(typedBeforeFull) == "xy\u007f\u007f" &&
                terminalA.pastes.any { it.bytes.decodeToString() == largeFull }
        }
        assertTrue(terminalA.pastes.last().bracketed)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun turningSuggestionsOffRestoresThePlainEditorAndDeletesByCodePoint() = keyboard {
        suggestions(true)
        runBlocking {
            assertTrue(f.owner.settings.update { it.copy(keyboardSuggestions = false) }.await())
        }
        frame()
        val plain = EditorInfo()
        val plainConnection = compose.runOnUiThread {
            textEditor()!!.onCreateInputConnection(plain)!!
        }
        assertNotEquals(0, plain.inputType and EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        // A deletion in characters is a Backspace each there too.
        compose.runOnUiThread {
            assertTrue(plainConnection.deleteSurroundingTextInCodePoints(1, 0))
        }
        typesNext("\u007f")
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun changingTextSizeKeepsTheFocusedKeyHandler() = keyboard {
        val handlers = compose.runOnUiThread { view.glView.keyHandlersForTesting() }
        runBlocking {
            assertTrue(f.owner.setViewport(DesktopViewport(0f, 0f, 1.25f)).await())
        }
        frame()
        runBlocking { assertTrue(f.owner.setViewport(DesktopViewport()).await()) }
        frame()
        assertEquals(
            handlers,
            compose.runOnUiThread { view.glView.keyHandlersForTesting() },
        )
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aShortEdgePullOrADragBeforeTheHoldKeepsTheKeyboardClosed() = keyboard {
        touchView(view, android.view.MotionEvent.ACTION_DOWN, Triple(0, 200f, 292f))
        idle(350)
        touchView(view, android.view.MotionEvent.ACTION_MOVE, Triple(0, 200f, 282f))
        touchView(view, android.view.MotionEvent.ACTION_UP, Triple(0, 200f, 282f))
        frame()
        assertEquals(false, allowed())
        touchView(view, android.view.MotionEvent.ACTION_DOWN, Triple(0, 200f, 292f))
        touchView(view, android.view.MotionEvent.ACTION_MOVE, Triple(0, 200f, 232f))
        touchView(view, android.view.MotionEvent.ACTION_UP, Triple(0, 200f, 232f))
        compose.waitUntil(2_000) {
            frame()
            f.repo.saved.viewport != DesktopViewport()
        }
        assertEquals(false, allowed())
        runBlocking { assertTrue(f.owner.setViewport(DesktopViewport()).await()) }
        frame()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aThirdFingerTakesTheKeyboardPullOverForTheDesktop() = keyboard {
        touchView(view, android.view.MotionEvent.ACTION_DOWN, Triple(0, 200f, 292f))
        idle(350)
        touchView(view, android.view.MotionEvent.ACTION_MOVE, Triple(0, 200f, 262f))
        frame()
        assertTrue(sheet())
        touchView(
            view,
            android.view.MotionEvent.ACTION_POINTER_DOWN,
            Triple(0, 200f, 262f),
            Triple(1, 100f, 280f),
            index = 1,
        )
        touchView(
            view,
            android.view.MotionEvent.ACTION_POINTER_DOWN,
            Triple(0, 200f, 262f),
            Triple(1, 100f, 280f),
            Triple(2, 300f, 280f),
            index = 2,
        )
        touchView(
            view,
            android.view.MotionEvent.ACTION_MOVE,
            Triple(0, 230f, 262f),
            Triple(1, 130f, 280f),
            Triple(2, 330f, 280f),
        )
        frame()
        assertFalse(sheet())
        assertEquals(
            TerminalGlPreview(1f, 30f, 0f),
            compose.runOnUiThread { view.glView.previewForTesting() },
        )
        touchView(
            view,
            android.view.MotionEvent.ACTION_CANCEL,
            Triple(0, 230f, 262f),
            Triple(1, 130f, 280f),
            Triple(2, 330f, 280f),
        )
        frame()
        assertEquals(false, allowed())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aHeldEdgePullShowsTheKeyboardAndReservesSpaceAboveIt() = keyboard {
        pull()
        assertEquals(true, allowed())
        ime(true)
        frame()
        assertEquals(
            "the keyboard excludes logical space without padding the surface",
            0,
            view.paddingBottom,
        )
        assertEquals(302, view.glView.height)
        assertEquals(
            302 - 120 - view.extraKeysRow.height,
            view.scene.value.desktop.height,
        )
        // Not while it is open: the edge is the terminal's again.
        touchView(view, android.view.MotionEvent.ACTION_DOWN, Triple(0, 200f, 170f))
        idle(350)
        touchView(view, android.view.MotionEvent.ACTION_MOVE, Triple(0, 200f, 160f))
        frame()
        assertFalse(sheet())
        touchView(view, android.view.MotionEvent.ACTION_CANCEL, Triple(0, 200f, 160f))
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theRequestedKeyboardFollowsFocusAndSurvivesAHiddenDesktop() = keyboard {
        pull()
        ime(true)
        frame()
        // An open keyboard follows focus; the handoff's brief hide is no dismissal.
        compose.runOnUiThread { f.owner.focus("b") }
        frame()
        ime(false)
        idle(IME_DISMISS_GRACE_MILLIS / 2)
        ime(true)
        idle(IME_DISMISS_GRACE_MILLIS * 2)
        assertEquals(true, allowed())
        // A route over the desktop hides the keyboard with it: no dismissal, however long the
        // route stays or the
        // keyboard takes to come back after it (the nightly emulator's took over the grace, and
        // its request lapsed).
        compose.runOnUiThread {
            view.shown = false
            view.visibility = android.view.View.GONE
        }
        frame()
        ime(false)
        idle(IME_DISMISS_GRACE_MILLIS * 2)
        compose.runOnUiThread {
            view.shown = true
            view.visibility = android.view.View.VISIBLE
        }
        frame()
        idle(IME_DISMISS_GRACE_MILLIS * 2)
        assertEquals(true, allowed())
        ime(true)
        frame()
        key(android.view.KeyEvent.KEYCODE_Y)
        compose.waitUntil(2_000) {
            shadowOf(Looper.getMainLooper()).idle()
            typed("b") == "y"
        }
        assertEquals("", typed("a"))
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun dismissingTheKeyboardEndsTheRequestEvenIfARouteCoversTheDesktop() = keyboard {
        pull()
        ime(true)
        frame()
        val shows = compose.runOnUiThread { view.glView.softKeyboardShowsForTesting() }
        ime(false)
        idle(IME_DISMISS_GRACE_MILLIS + 100)
        frame()
        assertEquals(
            shows,
            compose.runOnUiThread { view.glView.softKeyboardShowsForTesting() },
        )
        assertEquals(false, allowed())
        assertEquals(0, view.paddingBottom)
        // So does one a route opens over within the grace: the route hid nothing, and nothing
        // asks it back after.
        pull()
        ime(true)
        frame()
        ime(false)
        idle(IME_DISMISS_GRACE_MILLIS / 2)
        compose.runOnUiThread {
            view.shown = false
            view.visibility = android.view.View.GONE
        }
        frame()
        idle(IME_DISMISS_GRACE_MILLIS)
        compose.runOnUiThread {
            view.shown = true
            view.visibility = android.view.View.VISIBLE
        }
        frame()
        assertEquals(false, allowed())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun losingFocusDropsThePlainEditorsCompositionAndEndsTheRequest() = keyboard {
        compose.runOnUiThread { f.owner.focus("b") }
        frame()
        pull()
        assertEquals(true, allowed())
        val composing = compose.runOnUiThread {
            textEditor()!!.onCreateInputConnection(EditorInfo())!!
        }
        compose.runOnUiThread { assertTrue(composing.setComposingText("z", 1)) }
        tap(view, 200f, 280f)
        compose.waitUntil(2_000) {
            frame()
            f.repo.saved.focusedTileId == null
        }
        frame()
        assertNull(compose.runOnUiThread { textEditor() })
        compose.runOnUiThread { composing.closeConnection() }
        frame()
        assertEquals("", typed("b"))
        compose.runOnUiThread { f.owner.focus("a") }
        frame()
        assertEquals(false, allowed())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theActivityCanRestoreTheSavedKeyboardRequest() = keyboard {
        compose.runOnUiThread { view.softKeyboardRequested = true }
        frame()
        assertEquals(true, allowed())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun dismissingSuppressesShowOnTargetChangeUntilDismissalEndsOrCancels() = keyboard {
        pull()
        ime(true)
        frame()
        val shows = compose.runOnUiThread { view.glView.softKeyboardShowsForTesting() }
        // Hide IME to start the dismissal grace, then reset the applied state (as a pane switch or
        // hideSoftKeyboard does) while dismissal is still pending: showIme must stay suppressed.
        ime(false)
        frame()
        compose.runOnUiThread {
            view.glView.hideSoftKeyboard()
            view.glView.softKeyboard = false
            view.glView.softKeyboard = true
        }
        assertEquals(shows, compose.runOnUiThread { view.glView.softKeyboardShowsForTesting() })
        // Cancelling the dismissal (for example, focus loss interrupting it) clears the suppression
        // and lets the unapplied request show again.
        compose.runOnUiThread { view.glView.softKeyboardDismissing = false }
        assertEquals(shows + 1, compose.runOnUiThread { view.glView.softKeyboardShowsForTesting() })
    }

    @Config(shadows = [RecordingInputMethodManager::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun switchingTilesWhileWindowFocusIsLostDefersInputRestartUntilFocusReturns() = keyboard {
        pull()
        ime(true)
        frame()
        RecordingInputMethodManager.calls.clear()
        compose.runOnUiThread { activity.get().window.decorView.dispatchWindowFocusChanged(false) }
        compose.runOnUiThread { f.owner.focus("b") }
        frame()
        assertEquals(
            "target switch must not restart input while unfocused",
            0,
            RecordingInputMethodManager.calls.count { it == "restart" },
        )
        compose.runOnUiThread { activity.get().window.decorView.dispatchWindowFocusChanged(true) }
        frame()
        assertEquals(
            "deferred restart must fire once when window focus returns",
            1,
            RecordingInputMethodManager.calls.count { it == "restart" },
        )
    }

    private fun keyboard(block: KeyboardDesktop.() -> Unit) {
        val desktop = KeyboardDesktop()
        try {
            desktop.start()
            desktop.block()
        } finally {
            desktop.close()
        }
    }

    /** Tiles a and b are live on a 400 by 302 desktop. The bottom 32 px accept a keyboard pull. */
    private inner class KeyboardDesktop {
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        lateinit var view: DesktopView
        val engine
            get() = f.owner.controller("a")!!.frame.value!!.panes.single().engine

        var expected = ""
            private set

        fun start() {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
        }

        fun close() = compose.runOnIdle {
            if (::view.isInitialized) view.release()
            activity.get().setContent {}
            f.close()
        }

        fun suggestions(enabled: Boolean) {
            runBlocking {
                assertTrue(
                    f.owner.settings.update { it.copy(keyboardSuggestions = enabled) }.await(),
                )
            }
            frame()
        }

        /** Sends a command through the IME and echoes it to the active editor. */
        fun typeCommand(command: String): android.view.inputmethod.InputConnection {
            suggestions(true)
            output("\u001b[H\u001b[2J", 0 to 0)
            val conn = compose.runOnUiThread {
                textEditor()!!.onCreateInputConnection(EditorInfo())!!
            }
            compose.runOnUiThread { assertTrue(conn.commitText(command, 1)) }
            typesNext(command)
            output(command, 0 to command.length)
            return conn
        }

        /** Publishes a shell command and opens a fresh editor after its line watcher sees it. */
        fun editorAt(command: String): android.view.inputmethod.InputConnection {
            suggestions(true)
            output("\u001b[H\u001b[2J$ " + command, 0 to command.length + 2)
            compose.waitUntil(2_000) {
                frame()
                held() == command
            }
            return compose.runOnUiThread { textEditor()!!.onCreateInputConnection(EditorInfo())!! }
        }

        fun cursor() = compose.runOnUiThread { engine.emulator.value!!.cursorForTesting()!! }

        fun output(text: String, cursor: Pair<Int, Int>) {
            runBlocking { engine.writeOutput(text.toByteArray()) }
            compose.waitUntil(2_000) {
                frame()
                cursor() == cursor
            }
            idle(700)
        }

        fun typesNext(more: String) {
            expected += more
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                typed("a") == expected
            }
        }

        fun held() = compose.runOnUiThread {
            textEditor()!!
                .onCreateInputConnection(EditorInfo())!!
                .getTextBeforeCursor(1024, 0)
                .toString()
        }

        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }

        fun allowed() = compose.runOnUiThread { textEditor()?.softKeyboardAllowedForTesting() }

        fun typed(id: String) =
            f.raw.connections
                .first { it.snapshots.first().sessionId == (if (id == "a") 42uL else 43uL) }
                .inputs
                .flatMap { it.second.toList() }
                .toByteArray()
                .decodeToString()

        fun key(code: Int) = compose.runOnUiThread {
            val editor = textEditor()!!
            assertTrue("the editor has focus for hardware keys", editor.isFocused)
            editor.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
            editor.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
        }

        fun ime(visible: Boolean) = compose.runOnUiThread {
            activity
                .get()
                .window
                .decorView
                .dispatchApplyWindowInsets(
                    android.view.WindowInsets.Builder()
                        .setInsets(
                            android.view.WindowInsets.Type.ime(),
                            android.graphics.Insets.of(0, 0, 0, if (visible) 120 else 0),
                        )
                        .setVisible(android.view.WindowInsets.Type.ime(), visible)
                        .build(),
                )
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun sheet() = compose.runOnUiThread {
            view.glView
                .chromeForTesting()
                .layers
                .flatMap { it.under }
                .any { it is TerminalGlFill && it.color == DesktopPalette.LIGHT.secondaryContainer }
        }

        // A hold at the bottom edge, then a pull up past half of it.
        fun pull() {
            touchView(view, android.view.MotionEvent.ACTION_DOWN, Triple(0, 200f, 292f))
            idle(350)
            touchView(view, android.view.MotionEvent.ACTION_MOVE, Triple(0, 200f, 212f))
            frame()
            assertTrue("its sheet follows the finger", sheet())
            touchView(view, android.view.MotionEvent.ACTION_UP, Triple(0, 200f, 212f))
            frame()
            assertFalse(sheet())
        }
    }

    /** Records the editor's selection reports and restart requests. */
    @Implements(InputMethodManager::class)
    class RecordingInputMethodManager : ShadowInputMethodManager() {
        @Implementation
        fun updateSelection(
            view: View?,
            selStart: Int,
            selEnd: Int,
            candidatesStart: Int,
            candidatesEnd: Int,
        ) {
            calls += "report $selStart $selEnd $candidatesStart $candidatesEnd"
        }

        @Implementation
        public override fun restartInput(view: View?) {
            calls += "restart"
        }

        companion object {
            val calls = mutableListOf<String>()
        }
    }

    @Config(shadows = [RecordingInputMethodManager::class])
    @Test
    fun theDesktopsKeyboardTakesPlainKeysWhereAPluginSaysNothingIsEdited() {
        // With Keyboard suggestions on, a pane whose plugin says no text is being edited, such as a
        // pager, one of
        // tmux's modes, or Neovim's normal mode, gets the plain-keys editor. The keyboard restarts
        // only when that
        // changes (docs/program-plugins.md, "Where it plugs in").
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }
        fun restarts() = RecordingInputMethodManager.calls.count { it == "restart" }
        // Read without making a connection, which would give the keyboard's model a fresh editor.
        fun plain() = compose.runOnUiThread { !view!!.glView.fullEditorForTesting() }
        // The restarts once past the watch's longest wait for the line (3 s), so one its check
        // makes counts too.
        fun settled(): Int {
            idle(3_500)
            frame()
            return restarts()
        }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(keyboardSuggestions = true) }.await())
            }
            frame()
            assertFalse(plain())
            val a = f.owner.controller("a")!!
            val pane = a.frame.value!!.panes.single()
            fun runs(command: String, inMode: Boolean = false) =
                a.programs.report(mapOf(pane.snapshot.id to PaneFacts(command, "", inMode)))
            // Output the screen then shows, as termlib's worker publishes it (on real time).
            fun output(text: String, shows: String) {
                runBlocking { pane.engine.writeOutput(text.toByteArray()) }
                compose.waitUntil(2_000) {
                    frame()
                    pane.engine.emulator.value!!.visibleTextForTesting().contains(shows)
                }
            }
            RecordingInputMethodManager.calls.clear()
            runs("less")
            compose.waitUntil(2_000) {
                frame()
                plain()
            }
            assertEquals(1, settled())
            // Its screen changing, tmux's mode over it, and Keyboard suggestions turned off and on
            // change nothing.
            output("page two", "page two")
            runs("less", inMode = true)
            repeat(5) { frame() }
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(keyboardSuggestions = false) }.await())
            }
            frame()
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(keyboardSuggestions = true) }.await())
            }
            repeat(5) { frame() }
            assertTrue(plain())
            assertEquals(1, settled())
            // A shell edits its line: the full editor again.
            runs("bash")
            compose.waitUntil(2_000) {
                frame()
                !plain()
            }
            assertEquals(2, settled())
            // Neovim, its mode as its cursor says: normal mode's steady block, plain keys, kept
            // through operator-pending mode's
            // underline (`d` before its motion); insert mode's bar, the full editor.
            runs("nvim")
            repeat(5) { frame() }
            assertEquals(2, settled())
            output("\u001b[2 q-", "two-")
            compose.waitUntil(2_000) {
                frame()
                plain()
            }
            assertEquals(3, settled())
            output("\u001b[4 q=", "two-=")
            assertTrue(plain())
            output("\u001b[2 q+", "two-=+")
            assertTrue(plain())
            assertEquals(3, settled())
            output("\u001b[6 q", "two-=+")
            compose.waitUntil(2_000) {
                frame()
                !plain()
            }
            assertEquals(4, settled())
            // Another tile taking keys restarts the keyboard once, as it always does, with the
            // editor its program needs: b's
            // pager the plain one, then a's Neovim in insert mode the full one.
            val b = f.owner.controller("b")!!
            b.programs.report(
                mapOf(b.frame.value!!.panes.single().snapshot.id to PaneFacts("less", "", false)),
            )
            runBlocking { assertTrue(f.owner.focus("b").await()) }
            compose.waitUntil(2_000) {
                frame()
                plain()
            }
            assertEquals(5, settled())
            runBlocking { assertTrue(f.owner.focus("a").await()) }
            compose.waitUntil(2_000) {
                frame()
                !plain()
            }
            assertEquals(6, settled())
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Config(shadows = [RecordingInputMethodManager::class])
    @Test
    fun passwordAndNoEchoPromptsStayPlainWithoutRestartLoops() {
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }
        fun restarts() = RecordingInputMethodManager.calls.count { it == "restart" }
        fun plain() = compose.runOnUiThread { !view!!.glView.fullEditorForTesting() }
        fun connect(): Pair<EditorInfo, android.view.inputmethod.InputConnection> =
            compose.runOnUiThread {
                val info = EditorInfo()
                val connection = textEditor()!!.onCreateInputConnection(info)!!
                info to connection
            }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(keyboardSuggestions = true) }.await())
            }
            frame()
            assertFalse(plain())
            val a = f.owner.controller("a")!!
            val pane = a.frame.value!!.panes.single()
            fun output(text: String, shows: String) {
                runBlocking { pane.engine.writeOutput(text.toByteArray()) }
                compose.waitUntil(2_000) {
                    frame()
                    pane.engine.emulator.value!!.visibleTextForTesting().contains(shows)
                }
            }
            fun clearAndWrite(line: String, expected: String = line.trim()) {
                output("\u001b[H\u001b[2J$line", expected)
            }

            // Layer 1: generic password prompts switch to the plain password editor proactively,
            // stay plain across pauses and masked feedback, and restore full suggestions on return.
            RecordingInputMethodManager.calls.clear()
            clearAndWrite("[sudo] password for tim: ")
            compose.waitUntil(2_000) {
                frame()
                plain()
            }
            val (sudoInfo, sudoConn) = connect()
            assertNotEquals(0, sudoInfo.inputType and EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
            val restartsAtPrompt = restarts()
            for (ch in listOf("S", "3", "c", "r", "!", "t")) {
                compose.runOnUiThread { assertTrue(sudoConn.commitText(ch, 1)) }
                idle(1_200)
                frame()
            }
            assertTrue("sudo prompt must remain in plain password mode", plain())
            assertEquals(
                "typing a sudo password must not loop restartInput",
                restartsAtPrompt,
                restarts(),
            )
            // Masked sudo pwfeedback keeps plain mode without restarting.
            output("*", "[sudo] password for tim: *")
            output("**", "[sudo] password for tim: ***")
            idle(1_200)
            frame()
            assertTrue(plain())
            assertEquals(restartsAtPrompt, restarts())
            // Passphrase and PIN cues also trigger Layer 1, while non-cue / shell prompts do not.
            clearAndWrite("Enter passphrase for key '/id': ")
            compose.waitUntil(2_000) {
                frame()
                plain()
            }
            clearAndWrite("Enter PIN: ")
            compose.waitUntil(2_000) {
                frame()
                plain()
            }
            clearAndWrite("$ ")
            compose.waitUntil(2_000) {
                frame()
                !plain()
            }
            // Negative guards: shell prompt markers, OSC 133 command input, and substrings like
            // "alpine:" or "spinning:" stay in the full editor.
            for (safe in listOf("$ echo password:", "alpine: ", "spinning: ")) {
                clearAndWrite(safe, safe.trim())
                idle(400)
                frame()
                assertFalse("must not falsely trigger password mode for '$safe'", plain())
            }
            clearAndWrite("\u001b]133;B\u0007password: ", "password:")
            idle(400)
            frame()
            assertFalse("OSC 133 COMMAND_INPUT line must stay in full editor", plain())
            // Mid-line cursor before non-blank text ("password: value" with cursor after ": ")
            // does not trigger Layer 1 password mode.
            clearAndWrite("password: value\u001b[1;11H", "password: value")
            idle(400)
            frame()
            assertFalse("mid-line cursor on password text must stay in full editor", plain())

            // Tapping Shift, pausing 900 ms, then typing on a normal 150 ms link must not expire
            // an old Shift deadline and falsely flip to plain password mode.
            clearAndWrite("$ ")
            idle(1_200)
            frame()
            val (_, shiftConn) = connect()
            compose.runOnUiThread {
                shiftConn.sendKeyEvent(
                    android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN,
                        android.view.KeyEvent.KEYCODE_SHIFT_LEFT,
                    ),
                )
                shiftConn.sendKeyEvent(
                    android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_UP,
                        android.view.KeyEvent.KEYCODE_SHIFT_LEFT,
                    ),
                )
            }
            idle(900)
            frame()
            compose.runOnUiThread { assertTrue(shiftConn.setComposingText("H", 1)) }
            idle(200)
            frame()
            assertFalse("Shift pause must not cause false no-echo before echo arrives", plain())
            output("H", "$ H")
            compose.runOnUiThread { assertTrue(shiftConn.commitText("H", 1)) }
            idle(1_200)
            frame()
            assertFalse(plain())

            // Layer 2: an unrecognized non-English / bare no-echo prompt stops restarting once
            // detected even while typing continuously (no 1 s pause between keys).
            clearAndWrite("Secret: ")
            idle(1_200)
            frame()
            assertFalse(plain())
            RecordingInputMethodManager.calls.clear()
            val (_, secretConn) = connect()
            // Continuous typing every 200 ms across 1.4 s must still trip the anchored 1 s watch.
            for (ch in listOf("a", "b", "c", "d", "e", "f", "g")) {
                compose.runOnUiThread { assertTrue(secretConn.commitText(ch, 1)) }
                idle(200)
                frame()
            }
            compose.waitUntil(2_000) {
                frame()
                plain()
            }
            val restartsAfterNoEcho = restarts()
            assertEquals(
                "entering dynamic no-echo mode must restart at most once",
                1,
                restartsAfterNoEcho,
            )
            val (_, plainSecretConn) = connect()
            for (ch in listOf("1", "2", "!", "@")) {
                compose.runOnUiThread { assertTrue(plainSecretConn.commitText(ch, 1)) }
                idle(1_200)
                frame()
            }
            assertTrue(plain())
            assertEquals(restartsAfterNoEcho, restarts())
            // Moving to a new row exits dynamic no-echo mode cleanly.
            output("\r\n$ ", "$")
            compose.waitUntil(2_000) {
                frame()
                !plain()
            }

            // Layer 2 masked echo on a non-English prompt (for example, Passwort: ***): trips once,
            // stays plain through more masks and masked Backspace, and exits on shell prompt
            // return.
            clearAndWrite("Passwort: ")
            idle(1_200)
            frame()
            assertFalse(plain())
            RecordingInputMethodManager.calls.clear()
            val (_, maskConn) = connect()
            for (i in 1..6) {
                compose.runOnUiThread { assertTrue(maskConn.commitText("x", 1)) }
                output("*", "Passwort: " + "*".repeat(i))
                idle(250)
                frame()
            }
            compose.waitUntil(2_000) {
                frame()
                plain()
            }
            val restartsAfterMask = restarts()
            assertEquals(1, restartsAfterMask)
            output("*", "Passwort: *******")
            output("\b \b", "Passwort: ******")
            idle(1_200)
            frame()
            assertTrue(plain())
            assertEquals(restartsAfterMask, restarts())
            // Entering alternate screen (such as sudo vim) exits dynamic no-echo mode.
            output("\u001b[?1049h\u001b[Hvim", "vim")
            compose.waitUntil(2_000) {
                frame()
                !plain()
            }
            output("\u001b[?1049l", "Passwort:")

            // Slow-link recovery: if a normal shell prompt echoes late (> 1 s), dynamic no-echo
            // exits automatically the moment the real echo arrives.
            clearAndWrite("$ ")
            idle(1_200)
            frame()
            assertFalse(plain())
            val (_, slowConn) = connect()
            compose.runOnUiThread { assertTrue(slowConn.setComposingText("hello", 1)) }
            idle(1_300)
            frame()
            assertTrue("un-echoed composition after 1 s falls back to plain mode", plain())
            output("hello", "$ hello")
            compose.waitUntil(2_000) {
                frame()
                !plain()
            }
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Config(shadows = [RecordingInputMethodManager::class])
    @Test
    fun theDesktopsKeyboardReplaysRecordedGboardTraces() {
        // Gboard's calls, as a Pixel 5 recorded them with `scripts/android/gboard-trace.py`, replay
        // with their timing into an editor over the screen as it was, shown as the phone's desktop
        // watched it. Each burst of calls sends the terminal the same bytes, and the editor tells
        // the keyboard the same things at the same points (its selection reports and restarts). A
        // new connection comes only after the editor asks for one, and it starts as the phone's
        // did. The keyboard's Paste pastes the clipboard.
        val traces =
            (javaClass.classLoader!!.getResource("gboard-traces")?.let {
                    java.io.File(it.toURI()).listFiles()
                } ?: emptyArray())
                .filter { it.name.endsWith(".json") }
                .sortedBy { it.name }
        assertTrue("traces recorded", traces.isNotEmpty())
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        var view: DesktopView? = null
        fun connection() = f.raw.connections.first { it.snapshots.first().sessionId == 42uL }
        // The bytes so far: termlib turns keys and text into bytes on its own threads, then posts
        // them to the main looper.
        fun typed(): String {
            f.owner
                .controller("a")
                ?.frame
                ?.value
                ?.panes
                ?.single()
                ?.engine
                ?.emulator
                ?.value
                ?.awaitInputForTesting()
            compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idle() }
            return connection().inputs.flatMap { it.second.toList() }.toByteArray().decodeToString()
        }
        // The app's pastes, which the keyboard's Paste and its multi-line commits ask for: they
        // aren't keyboard input, so the
        // trace's bytes don't hold them.
        fun pasted() = connection().pastes.joinToString("") { it.bytes.decodeToString() }
        fun find(v: android.view.View, description: String): android.view.View? =
            if (v.contentDescription == description) v
            else
                (v as? android.view.ViewGroup)?.let { g ->
                    (0 until g.childCount).firstNotNullOfOrNull {
                        find(g.getChildAt(it), description)
                    }
                }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            // The keyboard shows, as on the phone, with the key row above it.
            compose.runOnUiThread {
                activity
                    .get()
                    .window
                    .decorView
                    .dispatchApplyWindowInsets(
                        android.view.WindowInsets.Builder()
                            .setInsets(
                                android.view.WindowInsets.Type.ime(),
                                android.graphics.Insets.of(0, 0, 0, 120),
                            )
                            .setVisible(android.view.WindowInsets.Type.ime(), true)
                            .build(),
                    )
                val root = activity.get().window.decorView
                root.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(
                        root.width,
                        android.view.View.MeasureSpec.EXACTLY,
                    ),
                    android.view.View.MeasureSpec.makeMeasureSpec(
                        root.height,
                        android.view.View.MeasureSpec.EXACTLY,
                    ),
                )
                root.layout(root.left, root.top, root.right, root.bottom)
            }
            idle(80)
            val engine = f.owner.controller("a")!!.frame.value!!.panes.single().engine
            fun cursor() = compose.runOnUiThread { engine.emulator.value!!.cursorForTesting()!! }
            for (file in traces) {
                val trace =
                    kotlinx.serialization.json.Json.parseToJsonElement(file.readText()).jsonObject
                fun text(key: String) = trace[key]!!.jsonPrimitive.content
                fun ints(element: kotlinx.serialization.json.JsonElement) =
                    element.jsonArray.map { it.jsonPrimitive.content.toInt() }
                // Keyboard suggestions as the phone had it: off, the editor is a plain key source.
                val suggestions = trace["suggestions"]!!.jsonPrimitive.boolean
                runBlocking {
                    assertTrue(
                        f.owner.settings
                            .update { it.copy(keyboardSuggestions = suggestions) }
                            .await(),
                    )
                }
                // And the clipboard, for the keyboard's clipboard chip and its Paste.
                trace["clipboard"]?.let { clip ->
                    compose.runOnUiThread {
                        activity
                            .get()
                            .getSystemService(android.content.ClipboardManager::class.java)
                            .setPrimaryClip(
                                android.content.ClipData.newPlainText(
                                    "",
                                    clip.jsonPrimitive.content,
                                ),
                            )
                    }
                }
                // The screen before the cursor as the phone's desktop watched it: shown without the
                // clock moving, and taken
                // by the desktop's watch at this time, so the editor's settle timers see it as they
                // did there.
                fun show(screen: String, command: String) {
                    runBlocking { engine.writeOutput("\r\u001b[K$screen".toByteArray()) }
                    // A cell per character as the terminal joins them (an emoji with its joiners is
                    // one), two for an emoji.
                    val characters =
                        java.text.BreakIterator.getCharacterInstance().apply { setText(screen) }
                    var column = 0
                    var from = characters.first()
                    while (true) {
                        val to =
                            characters.next().takeIf { it != java.text.BreakIterator.DONE } ?: break
                        column +=
                            if (screen.substring(from, to).codePoints().anyMatch { it >= 0x1F000 })
                                2
                            else 1
                        from = to
                    }
                    runCatching {
                        compose.waitUntil(2_000) {
                            compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idle() }
                            cursor().second == column &&
                                (!suggestions ||
                                    compose.runOnUiThread {
                                        view!!.glView.watchedLineForTesting()
                                    } == command)
                        }
                    }
                        .onFailure {
                            fail(
                                "${file.name}: \"$screen\" isn't shown, or the desktop's watch didn't take \"$command\"",
                            )
                        }
                }
                show(text("prompt") + text("before"), text("before"))
                val events = trace["events"]!!.jsonArray.map { it.jsonObject }
                fun t(event: kotlinx.serialization.json.JsonObject) =
                    event["t"]!!.jsonPrimitive.long
                fun call(event: kotlinx.serialization.json.JsonObject) =
                    event["call"]?.jsonPrimitive?.content?.takeIf {
                        it != "report" && it != "restart"
                    }
                // The keyboard's connection from before the trace, unless opening the keyboard made
                // one: of the input type
                // the phone's editor had.
                var connection: android.view.inputmethod.InputConnection? = null
                if (events.firstOrNull()?.let(::call) != "created")
                    compose.runOnUiThread {
                        val info = EditorInfo()
                        connection = textEditor()!!.onCreateInputConnection(info)
                        assertEquals(
                            "${file.name}: the editor's input type",
                            trace["inputType"]!!.jsonPrimitive.int,
                            info.inputType,
                        )
                    }
                // Long enough for the editor to take the line after any earlier input
                // (IME_LINE_UNCHANGED_MILLIS).
                idle(1_200)
                val start = typed().length
                val pastedFrom = pasted().length
                var restartsSeen = 0
                RecordingInputMethodManager.calls.clear()
                // The keyboard's calls in bursts, calls less than 30 ms apart: the phone sends a
                // call's bytes once its main
                // thread is free, after the calls already queued (a batch's end, say), so a burst's
                // bytes are compared
                // together. In their order with the screen as the phone's desktop watched it.
                val bursts = mutableListOf<MutableList<kotlinx.serialization.json.JsonObject>>()
                val timeline = mutableListOf<List<kotlinx.serialization.json.JsonObject>>()
                var lastCall = 0L
                for (event in events) {
                    if ("screen" in event) timeline += listOf(event)
                    if (call(event) == null && "app" !in event) continue
                    if (bursts.isEmpty() || t(event) - lastCall >= 30) {
                        bursts += mutableListOf<kotlinx.serialization.json.JsonObject>()
                        timeline += bursts.last()
                    }
                    bursts.last() += event
                    lastCall = t(event)
                }
                // Each burst's bytes: the phone's arrive once its main thread is free, within 75 ms
                // of its last call, so those
                // within 100 ms are its calls', and any later, before the next burst, a timer's
                // (300 ms or a second). And what
                // the editor told the keyboard: a report or restart within a burst (or 60 ms after
                // it, since the trace build
                // logs the watch's line on the main thread as the calls arm it) is its calls', a
                // later one a timer's or the
                // screen's.
                fun burstOf(event: kotlinx.serialization.json.JsonObject) = bursts.indexOfLast {
                    t(it.first()) <= t(event)
                }
                val expectedSent = MutableList(bursts.size) { "" }
                val expectedLate = MutableList(bursts.size) { "" }
                val expectedTold = mutableListOf<String>()
                for (event in events) {
                    val i = burstOf(event)
                    event["sent"]?.let {
                        assertTrue("${file.name}: bytes before the first call", i >= 0)
                        if (t(event) <= t(bursts[i].last()) + 100)
                            expectedSent[i] += it.jsonPrimitive.content
                        else expectedLate[i] += it.jsonPrimitive.content
                    }
                    val told =
                        when (event["call"]?.jsonPrimitive?.content) {
                            "report" -> "report " + ints(event["args"]!!).joinToString(" ")
                            "restart" -> "restart"
                            else -> continue
                        }
                    expectedTold +=
                        (if (i >= 0 && t(event) <= t(bursts[i].last()) + 60) "burst $i: "
                        else "after $i: ") + told
                }
                val told = mutableListOf<String>()
                fun tell(tag: String) =
                    RecordingInputMethodManager.calls.drop(told.size).forEach { told += tag + it }
                val sentByBurst = mutableListOf<String>()
                var sentFrom = start
                // What was sent since the last call of this.
                fun sent(): String {
                    val all = typed()
                    return all.substring(sentFrom).also { sentFrom = all.length }
                }
                var index = -1
                var at = 0L
                // When the last burst's own bytes end (100 ms after its last call), if not yet.
                var due: Long? = null
                for (step in timeline) {
                    due?.takeIf { t(step.first()) >= it }
                        ?.let {
                            idle((it - at).coerceIn(0, 1_500))
                            at = it
                            sentByBurst += "burst $index: " + sent()
                            due = null
                        }
                    idle((t(step.first()) - at).coerceIn(0, 1_500))
                    // (Never back: a screen logged in the middle of a burst comes after it.)
                    at = maxOf(at, t(step.last()))
                    tell("after $index: ")
                    if ("screen" in step[0]) {
                        show(
                            step[0]["screen"]!!.jsonPrimitive.content,
                            step[0]["command"]!!.jsonPrimitive.content,
                        )
                        continue
                    }
                    // What was sent since the last burst was its, or a timer's.
                    if (due != null) sentByBurst += "burst $index: " + sent()
                    if (index >= 0) sentByBurst += "after $index: " + sent()
                    else assertEquals("${file.name}: bytes before the first call", "", sent())
                    due = t(step.last()) + 100
                    index++
                    for (event in step) {
                        // The app's own controls, pressed in its key row.
                        event["app"]?.jsonPrimitive?.content?.let { label ->
                            compose.runOnUiThread {
                                assertTrue(
                                    label,
                                    find(view!!.extraKeysRow, label)!!.performClick(),
                                )
                            }
                        }
                        val call = call(event) ?: continue
                        val args = event["args"]!!.jsonArray
                        fun int(i: Int) = args[i].jsonPrimitive.content.toInt()
                        fun str(i: Int) = args[i].jsonPrimitive.content
                        compose.runOnUiThread {
                            if (call == "created") {
                                // The platform makes a new connection in answer to the editor's
                                // restart, which may be posted
                                // (after a key row press, say): so only the first one, or one after
                                // a restart by now.
                                shadowOf(Looper.getMainLooper()).idle()
                                val restarts =
                                    RecordingInputMethodManager.calls.count { it == "restart" }
                                assertTrue(
                                    "${file.name}: a new connection without a restart",
                                    connection == null || restarts > restartsSeen,
                                )
                                restartsSeen = restarts
                                val info = EditorInfo()
                                val closed = connection
                                connection = textEditor()!!.onCreateInputConnection(info)
                                assertEquals(
                                    "${file.name}: the new editor",
                                    args.take(3).map { it.jsonPrimitive.content.toInt() },
                                    listOf(
                                        info.inputType,
                                        info.initialSelStart,
                                        info.initialSelEnd,
                                    ),
                                )
                                // The platform then closes the old one, as the phone's did.
                                closed?.closeConnection()
                                return@runOnUiThread
                            }
                            val c = connection!!
                            when (call) {
                                "beginBatchEdit" -> c.beginBatchEdit()
                                "endBatchEdit" -> c.endBatchEdit()
                                "setSelection" -> c.setSelection(int(0), int(1))
                                "setComposingRegion" -> c.setComposingRegion(int(0), int(1))
                                "setComposingText" -> c.setComposingText(str(0), int(1))
                                "finishComposingText" -> c.finishComposingText()
                                "deleteSurroundingText" -> c.deleteSurroundingText(int(0), int(1))
                                "deleteSurroundingTextInCodePoints" ->
                                    c.deleteSurroundingTextInCodePoints(int(0), int(1))
                                "commitText" -> c.commitText(str(0), int(1))
                                "replaceText" -> c.replaceText(int(0), int(1), str(2), int(3), null)
                                "performContextMenuAction" -> c.performContextMenuAction(int(0))
                                "performEditorAction" -> c.performEditorAction(int(0))
                                "clearMetaKeyStates" -> c.clearMetaKeyStates(int(0))
                                // (Autocorrect's: the platform's editor only notes it.)
                                "commitCorrection" -> c.commitCorrection(null)
                                // (No trace has one yet: Gboard 18.4 sends Shift as keys and never
                                // asked.)
                                "caps" ->
                                    assertEquals(
                                        "${file.name}: capitals",
                                        int(1),
                                        c.getCursorCapsMode(int(0)),
                                    )
                                "sendKeyEvent" ->
                                    args[0].jsonObject.let { key ->
                                        c.sendKeyEvent(
                                            android.view.KeyEvent(
                                                0,
                                                0,
                                                key["action"]!!.jsonPrimitive.content.toInt(),
                                                key["code"]!!.jsonPrimitive.content.toInt(),
                                                0,
                                                key["meta"]!!.jsonPrimitive.content.toInt(),
                                            ),
                                        )
                                    }
                                else -> fail("${file.name}: no replay for $call")
                            }
                        }
                    }
                    tell("burst $index: ")
                }
                due?.let {
                    idle((it - at).coerceIn(0, 1_500))
                    sentByBurst += "burst $index: " + sent()
                }
                idle(1_500)
                tell("after $index: ")
                sentByBurst += "after $index: " + sent()
                val shown =
                    bursts.joinToString(" | ") { burst ->
                        burst.joinToString { (it["call"] ?: it["app"])!!.jsonPrimitive.content }
                    }
                assertEquals(
                    "${file.name}: the bytes each burst sent, and later ($shown)",
                    bursts.indices.flatMap {
                        listOf("burst $it: " + expectedSent[it], "after $it: " + expectedLate[it])
                    },
                    sentByBurst,
                )
                // As the keyboard hears it: the input method manager passes on a report only when
                // it changes.
                fun heard(told: List<String>) = told.filterIndexed { i, it ->
                    i == 0 ||
                        it.endsWith("restart") ||
                        it.substringAfter(": ") != told[i - 1].substringAfter(": ")
                }
                assertEquals(
                    "${file.name}: what the editor told the keyboard, and when ($shown)",
                    heard(expectedTold),
                    heard(told),
                )
                // The keyboard's Paste is the app's paste of the clipboard, and a multi-line commit
                // the app pasted its own.
                val pastes =
                    events.joinToString("") { event ->
                        event["pasted"]?.jsonPrimitive?.content
                            ?: if (
                                call(event) == "performContextMenuAction" &&
                                    ints(event["args"]!!) == listOf(android.R.id.paste)
                            )
                                text("clipboard")
                            else ""
                    }
                assertEquals(
                    "${file.name}: the app's pastes",
                    pastes,
                    pasted().substring(pastedFrom),
                )
            }
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }
}
