package com.tntmux.terminal.input

import com.tntmux.core.testing.FakeImeEditor
import com.tntmux.terminal.api.KeyboardKey
import com.tntmux.terminal.api.KeyboardOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// The settled check of a screen showing only the command before the cursor, no prompt.
private fun TerminalKeyboardModel.holdSettledLine(command: String) =
    holdSettledLine(command, command)

/**
 * The keyboard model (docs/keyboard.md, "Capabilities"): each keyboard call over a stand-in for the
 * platform's editor, and what goes to the terminal and back to the keyboard. The recorded Gboard
 * traces check the same model against the real keyboard's calls (DesktopKeyboardTest).
 */
class KeyboardModelTest {
    /** The terminal and the keyboard, as the events the model sends them. */
    private class Output : KeyboardOutput {
        private val events = mutableListOf<String>()
        var shortcuts = false
        var mask = 0
        var ascii = false

        override fun backspaces(count: Int) {
            if (count > 0) events += "bs $count"
        }

        override fun type(text: String) {
            if (text.isNotEmpty()) events += "type $text"
        }

        override fun commit(text: String) {
            if (text.isNotEmpty()) events += "commit $text"
        }

        // Whether the program takes a bracketed paste.
        var bracketed = false

        override fun paste(text: String): Boolean {
            if (bracketed) events += "paste $text"
            return bracketed
        }

        override fun deleteKey(): Boolean {
            events += "deleteKey"
            return true
        }

        override fun restart() {
            events += "restart"
        }

        override fun noEcho() {
            events += "noEcho"
        }

        // The desktop's watch, armed by the model: the model awaits the line, and the watch's check
        // comes.
        var onAwait: () -> Unit = {}
        var watches = 0

        override fun awaitLine() {
            watches++
            onAwait()
        }

        override fun report(
            selectionStart: Int,
            selectionEnd: Int,
            compositionStart: Int,
            compositionEnd: Int,
        ) {
            events += "report $selectionStart $selectionEnd $compositionStart $compositionEnd"
        }

        override fun pushText(token: Int) {
            events += "push $token"
        }

        override val shortcutModifiers
            get() = shortcuts

        override val modifierMask
            get() = mask

        override val forceAscii
            get() = ascii

        override fun finishShortcut(restartWhenStillActive: Boolean) {
            events += "finishShortcut $restartWhenStillActive"
        }

        /** The terminal took a key. */
        fun key() {
            events += "key"
        }

        fun take() = events.toList().also { events.clear() }
    }

    private class Rig(line: String = "") {
        val model = TerminalKeyboardModel()
        val editor = FakeImeEditor()
        val out = Output().also { it.onAwait = model::awaitLine }
        val keyboard = model.connect(editor, out, line)!!

        // A key as the terminal's key path takes it: it resets the editor, unless the editor keeps
        // it (a Backspace at its end),
        // then the terminal takes the key.
        fun key(
            down: Boolean = true,
            delete: Boolean = false,
            enter: Boolean = false,
            plain: Boolean = true,
            modifier: Boolean = false,
        ) =
            keyboard.sendKey(KeyboardKey(down, delete, enter, plain, modifier)) {
                if (down && !model.keepsEditable) model.reset()
                out.key()
                true
            }
    }

    @Test
    fun tappedLettersAndSwipedWordsGoOutAsCommittedAndTheKeyboardHearsItsCursor() {
        val r = Rig("echo ")
        assertFalse("a fresh editor holds only the line", r.model.holdsText)
        assertTrue(r.keyboard.commitText("h", 1))
        assertEquals(listOf("commit h", "report 6 6 -1 -1"), r.out.take())
        r.keyboard.commitText("ello", 1)
        assertEquals(listOf("commit ello", "report 10 10 -1 -1"), r.out.take())
        assertEquals("echo hello", r.editor.text)
        assertTrue("the keyboard's words", r.model.holdsText)
        // Until the line has been unchanged a second after them, a fresh editor waits for it.
        assertEquals("", r.model.initialLine("echo hel", shortcut = false))
        r.model.holdSettledLine("echo hello")
        assertEquals("echo hello", r.model.initialLine("echo hello", shortcut = false))
        r.out.take()
        // A commit asking for its cursor before the text leaves the keyboard's cursor at the end,
        // where the terminal's is.
        r.keyboard.commitText("!", 0)
        assertEquals(listOf("commit !", "report 11 11 -1 -1"), r.out.take())
        // Nothing committed sends nothing.
        r.keyboard.commitText("", 1)
        assertEquals(listOf("report 11 11 -1 -1"), r.out.take())
    }

    @Test
    fun aCompositionIsOnTheTerminalsLineAndOnlyItsChangesGoOut() {
        val r = Rig()
        r.keyboard.setComposingText("he", "he", 1)
        assertEquals(listOf("report 2 2 0 2", "type he"), r.out.take())
        r.keyboard.setComposingText("hel", "hel", 1)
        assertEquals(listOf("report 3 3 0 3", "type l"), r.out.take())
        r.keyboard.setComposingText("hel", "hel", 1)
        assertEquals("unchanged", listOf("report 3 3 0 3"), r.out.take())
        r.keyboard.setComposingText("hex", "hex", 1)
        assertEquals(
            "rewritten from where it differs",
            listOf("report 3 3 0 3", "bs 1", "type x"),
            r.out.take(),
        )
        r.keyboard.setComposingText("h", "h", 1)
        assertEquals(listOf("report 1 1 0 1", "bs 2"), r.out.take())
        r.keyboard.setComposingText("", "", 1)
        assertEquals("cleared", listOf("report 0 0 -1 -1", "bs 1"), r.out.take())
        r.keyboard.setComposingText("hi", "hi", 1)
        r.out.take()
        r.keyboard.commitText("hi", 1)
        assertEquals(
            "committed as composed: nothing more",
            listOf("report 2 2 -1 -1"),
            r.out.take(),
        )
        r.keyboard.setComposingText("wor", "wor", 1)
        assertEquals(listOf("report 5 5 2 5", "type wor"), r.out.take())
        r.keyboard.commitText("word ", 1)
        assertEquals(listOf("commit d ", "report 7 7 -1 -1"), r.out.take())
        r.keyboard.setComposingText("x", "x", 1)
        r.keyboard.finishComposingText()
        assertEquals(listOf("report 8 8 7 8", "type x", "report 8 8 -1 -1"), r.out.take())
        assertEquals("hiword x", r.editor.text)
    }

    @Test
    fun correctionsReplaceTheWordsOnTheLine() {
        // Gboard's autocorrect: the word re-opened as a composition, then the correction committed
        // over it.
        val r = Rig()
        r.keyboard.commitText("becuase", 1)
        r.out.take()
        assertTrue(r.keyboard.setComposingRegion(0, 7))
        assertEquals(listOf("report 7 7 0 7"), r.out.take())
        r.keyboard.commitText("because ", 1)
        assertEquals(listOf("bs 4", "commit ause ", "report 8 8 -1 -1"), r.out.take())
        // A suggestion's correction (replaceText, API 34).
        r.keyboard.replaceText(0, 8, "become", 1)
        assertEquals(listOf("bs 5", "commit ome", "report 6 6 -1 -1"), r.out.take())
        assertEquals("become", r.editor.text)
        r.keyboard.replaceText(0, 6, "become", 1)
        assertEquals("the same text sends nothing", listOf("report 6 6 -1 -1"), r.out.take())
        // A region past the text is one the editor no longer has: the keyboard starts afresh, and
        // its fresh editor waits for
        // the line.
        r.out.watches = 0
        assertFalse(r.keyboard.setComposingRegion(3, 9))
        assertEquals(listOf("restart"), r.out.take())
        assertEquals("", r.model.initialLine("become", shortcut = false))
        assertEquals("nothing to echo, so the desktop watches the line", 1, r.out.watches)
        // So is a replacement past the text (a suggestion's, from before a check took a shorter
        // line): nothing goes out
        // where its range ends.
        val past = Rig("become")
        assertFalse(past.keyboard.replaceText(3, 9, "coming", 1))
        assertEquals(listOf("restart"), past.out.take())
        assertEquals("become", past.editor.text)
        // From where the words differ, but never inside a character: these two emoji share their
        // first char.
        val emoji = Rig()
        emoji.keyboard.commitText("a😀", 1)
        emoji.out.take()
        emoji.keyboard.replaceText(0, 3, "a😁", 1)
        assertEquals(listOf("bs 1", "commit 😁", "report 3 3 -1 -1"), emoji.out.take())
        // A region or replacement from inside a character takes all of it: the terminal never holds
        // half of one.
        val split = Rig()
        split.keyboard.commitText("a😀 ", 1)
        assertTrue(split.keyboard.setComposingRegion(2, 4))
        split.out.take()
        split.keyboard.commitText("b", 1)
        assertEquals("ab", split.editor.text)
        assertEquals(listOf("bs 2", "commit b", "report 2 2 -1 -1"), split.out.take())
        split.keyboard.commitText("😀", 1)
        split.out.take()
        split.keyboard.replaceText(4, 3, "c", 1)
        assertEquals("abc", split.editor.text)
        assertEquals(listOf("bs 1", "commit c", "report 3 3 -1 -1"), split.out.take())
        // (A lone half is a character of its own.)
        val lone = Rig()
        lone.keyboard.commitText("a\uDE00\uDE00", 1)
        assertTrue(lone.keyboard.setComposingRegion(1, 2))
        assertEquals(1 to 2, lone.editor.compositionStart to lone.editor.compositionEnd)
    }

    @Test
    fun deletingAtTheEndSendsOneBackspacePerCharacterAndKeepsTheRestOfTheLine() {
        val r = Rig("echo one")
        assertTrue(r.keyboard.deleteSurroundingText(0, 0))
        assertEquals("a Backspace key", listOf("deleteKey"), r.out.take())
        r.keyboard.deleteSurroundingText(3, 0)
        assertEquals(listOf("bs 3", "report 5 5 -1 -1"), r.out.take())
        assertEquals("echo ", r.editor.text)
        assertFalse("still only the line", r.model.holdsText)
        // Past the editor's start: the line before it.
        r.keyboard.deleteSurroundingText(8, 0)
        assertEquals(listOf("bs 8", "report 0 0 -1 -1"), r.out.take())
        r.keyboard.deleteSurroundingText(10_000, 0)
        assertEquals("bounded", listOf("bs 4096", "report 0 0 -1 -1"), r.out.take())

        val emoji = Rig("a😀")
        emoji.keyboard.deleteSurroundingText(2, 0)
        assertEquals(
            "a surrogate pair is one character",
            listOf("bs 1", "report 1 1 -1 -1"),
            emoji.out.take(),
        )
        val half = Rig("a😀")
        half.keyboard.deleteSurroundingText(1, 0)
        assertEquals("never half of one", listOf("bs 1", "report 1 1 -1 -1"), half.out.take())
        assertEquals("a", half.editor.text)
        val points = Rig("a😀")
        points.keyboard.deleteSurroundingTextInCodePoints(1, 0)
        assertEquals(listOf("bs 1", "report 1 1 -1 -1"), points.out.take())
        val plainPoints = Rig("abc")
        plainPoints.keyboard.deleteSurroundingTextInCodePoints(1, 0)
        assertEquals(listOf("bs 1", "report 2 2 -1 -1"), plainPoints.out.take())
        assertTrue(points.keyboard.deleteSurroundingTextInCodePoints(-1, 0))
        assertTrue(points.keyboard.deleteSurroundingTextInCodePoints(0, -1))
        assertTrue(
            "nothing, not a Backspace",
            points.keyboard.deleteSurroundingTextInCodePoints(0, 0),
        )
        assertEquals(emptyList<String>(), points.out.take())
        // The keyboard's own words at the end go the same way, and stay its words.
        val words = Rig()
        words.keyboard.commitText("ab", 1)
        words.out.take()
        words.keyboard.deleteSurroundingText(1, 0)
        assertEquals(listOf("bs 1", "report 1 1 -1 -1"), words.out.take())
        assertTrue(words.model.holdsText)
    }

    @Test
    fun theDeleteGesturesPreviewIsTheKeyboardsAndItsDeletionGoesOutAtTheEnd() {
        val r = Rig("echo one two")
        r.keyboard.setSelection(9, 12)
        r.keyboard.setSelection(12, 12)
        r.keyboard.deleteSurroundingText(3, 0)
        assertEquals(
            listOf("report 9 12 -1 -1", "report 12 12 -1 -1", "bs 3", "report 9 9 -1 -1"),
            r.out.take(),
        )
    }

    @Test
    fun aMoveAwayFromTheEndIsHeardThenKeptAtTheEnd() {
        // Gboard's space-bar glide: the terminal's cursor stays at the end, and so does the
        // keyboard's.
        val r = Rig("echo one")
        r.keyboard.setSelection(5, 5)
        assertEquals(listOf("report 5 5 -1 -1", "report 8 8 -1 -1"), r.out.take())
        assertEquals(8, r.editor.selectionStart)
        // In a batch, the reports come at its end.
        r.keyboard.beginBatchEdit()
        r.keyboard.beginBatchEdit()
        r.keyboard.setSelection(2, 2)
        assertTrue("still in a batch", r.keyboard.endBatchEdit())
        assertEquals(emptyList<String>(), r.out.take())
        assertFalse(r.keyboard.endBatchEdit())
        assertEquals(listOf("report 2 2 -1 -1", "report 8 8 -1 -1"), r.out.take())
        assertFalse("an unmatched end", r.keyboard.endBatchEdit())
        // Not where the text no longer reaches.
        r.keyboard.beginBatchEdit()
        r.keyboard.setSelection(6, 6)
        r.keyboard.deleteSurroundingText(4, 0)
        r.keyboard.endBatchEdit()
        assertEquals(listOf("bs 4", "report 4 4 -1 -1"), r.out.take())
        // Nor past the end, where the cursor already is.
        val past = Rig("echo one")
        past.keyboard.setSelection(20, 20)
        assertEquals(listOf("report 8 8 -1 -1"), past.out.take())
        // Nor when a range follows in the same batch: the range is the keyboard's, and so is a
        // backward one.
        past.keyboard.beginBatchEdit()
        past.keyboard.setSelection(5, 5)
        past.keyboard.setSelection(2, 4)
        past.keyboard.endBatchEdit()
        assertEquals(listOf("report 2 4 -1 -1"), past.out.take())
        past.keyboard.beginBatchEdit()
        past.keyboard.setSelection(5, 5)
        past.keyboard.setSelection(8, 3)
        past.keyboard.endBatchEdit()
        assertEquals(listOf("report 8 3 -1 -1"), past.out.take())
        // A deletion then is before the range, away from the end: the editor's whole change.
        past.keyboard.deleteSurroundingText(1, 0)
        assertEquals("eco one", past.editor.text)
        assertEquals(listOf("bs 6", "commit o one", "report 7 2 -1 -1"), past.out.take())
    }

    @Test
    fun aBackspaceKeyAtTheEndKeepsTheEditorAndAnyOtherKeyClearsIt() {
        val r = Rig("echo one")
        assertTrue(r.key(delete = true))
        assertEquals(listOf("key", "report 7 7 -1 -1"), r.out.take())
        assertEquals("echo on", r.editor.text)
        r.key(down = false, delete = true)
        assertEquals("a key's release changes nothing else", listOf("key"), r.out.take())
        r.out.mask = 1
        r.key(delete = true)
        assertEquals(
            "with a sticky modifier it's another key",
            listOf("key", "report 0 0 -1 -1"),
            r.out.take(),
        )
        assertEquals("", r.editor.text)
        r.out.mask = 0
        r.key(delete = true)
        assertEquals("nothing to keep", listOf("key", "report 0 0 -1 -1"), r.out.take())
        val shift = Rig("echo ")
        shift.out.watches = 0
        // (Gboard's Shift goes down with no meta state of its own.)
        shift.key(modifier = true)
        assertEquals(
            "a modifier key keeps it, so the keyboard keeps its Shift",
            listOf("key"),
            shift.out.take(),
        )
        assertEquals("echo ", shift.editor.text)
        assertEquals(
            "it sends nothing to echo, and the desktop watches the line as after any key",
            1,
            shift.out.watches,
        )
        shift.key(down = false, modifier = true)
        shift.keyboard.commitText("Hello", 1)
        assertEquals(listOf("key", "commit Hello", "report 10 10 -1 -1"), shift.out.take())
        assertEquals("echo Hello", shift.editor.text)
        // Another key the keyboard sends (an arrow, say) clears it, and the desktop watches the
        // line.
        val cleared = Rig("echo ")
        cleared.out.watches = 0
        cleared.key()
        assertEquals(listOf("key", "report 0 0 -1 -1"), cleared.out.take())
        assertEquals(1, cleared.out.watches)
        // The words typed since then are all the editor holds, until they echo: then it takes the
        // whole line they end.
        cleared.keyboard.commitText("Hello", 1)
        cleared.keyboard.beginBatchEdit()
        cleared.model.holdSettledLine("echo Hello")
        cleared.model.validate("$ echo Hello", "echo Hello")
        assertEquals("not mid-edit", "Hello", cleared.editor.text)
        cleared.out.watches = 0
        cleared.keyboard.endBatchEdit()
        assertEquals("the desktop checks again once the edit ends", 1, cleared.out.watches)
        cleared.out.take()
        cleared.model.holdSettledLine("echo Hello")
        assertEquals("a second unchanged", listOf("report 10 10 -1 -1"), cleared.out.take())
        assertEquals("echo Hello", cleared.editor.text)
        // Nor over the delete gesture's range, until it lifts.
        val gesture = Rig("echo ")
        gesture.key()
        gesture.keyboard.commitText("Hello", 1)
        gesture.keyboard.setSelection(0, 5)
        gesture.model.holdSettledLine("echo Hello")
        assertEquals("Hello", gesture.editor.text)
        gesture.out.watches = 0
        gesture.keyboard.setSelection(1, 5)
        assertEquals("still a range", 0, gesture.out.watches)
        gesture.keyboard.setSelection(5, 5)
        assertEquals("lifted", 1, gesture.out.watches)
        gesture.model.holdSettledLine("echo Hello")
        assertEquals("echo Hello", gesture.editor.text)
        // Nor over a composition, until it's done.
        val composed = Rig("echo ")
        composed.key()
        composed.keyboard.setComposingText("Hello", "Hello", 1)
        composed.model.holdSettledLine("echo Hello")
        assertEquals("Hello", composed.editor.text)
        composed.out.watches = 0
        composed.keyboard.finishComposingText()
        assertEquals("finished", 1, composed.out.watches)
        composed.model.holdSettledLine("echo Hello")
        assertEquals("echo Hello", composed.editor.text)
        // Or words with a composition after them, until it's done.
        val more = Rig("echo ")
        more.key()
        more.keyboard.commitText("Hello ", 1)
        more.keyboard.setComposingText("wor", "wor", 1)
        more.model.holdSettledLine("echo Hello wor")
        assertEquals("Hello wor", more.editor.text)
        more.out.watches = 0
        more.keyboard.finishComposingText()
        assertEquals(1, more.out.watches)
        more.model.holdSettledLine("echo Hello wor")
        assertEquals("echo Hello wor", more.editor.text)
        // Nor before an Enter's replay, nor with a shortcut's modifier held.
        val entered = Rig("echo ")
        entered.keyboard.setComposingText("hi", "hi", 1)
        entered.key(enter = true)
        entered.model.holdSettledLine("x")
        assertEquals("", entered.editor.text)
        val modified = Rig("echo ")
        modified.key()
        modified.out.shortcuts = true
        modified.model.holdSettledLine("echo x")
        assertEquals("", modified.editor.text)
        modified.out.watches = 0
        modified.keyboard.setSelection(0, 0)
        assertEquals("still held", 0, modified.out.watches)
        modified.out.shortcuts = false
        modified.keyboard.setSelection(0, 0)
        assertEquals("let go, the desktop checks again", 1, modified.out.watches)
        modified.model.holdSettledLine("echo x")
        assertEquals("echo x", modified.editor.text)
        shift.editor.replace("echo")
        shift.key(delete = true, plain = false)
        assertEquals(
            "and a Backspace with its own modifier",
            listOf("key", "report 0 0 -1 -1"),
            shift.out.take(),
        )
        val composing = Rig()
        composing.keyboard.setComposingText("ab", "ab", 1)
        composing.out.take()
        composing.key(delete = true)
        assertEquals(
            "and a Backspace while composing",
            listOf("key", "report 0 0 -1 -1"),
            composing.out.take(),
        )
        assertEquals("", composing.editor.text)
        val failed = Rig("echo")
        failed.keyboard.sendKey(
            KeyboardKey(down = true, delete = true, enter = false, plain = true),
        ) {
            false
        }
        assertEquals(
            "a key the terminal didn't take",
            listOf("report 0 0 -1 -1"),
            failed.out.take(),
        )
    }

    @Test
    fun aBackspaceKeyAwayFromTheEndDeletesAtTheKeyboardsCursor() {
        val r = Rig("echo one")
        r.keyboard.setSelection(0, 4)
        r.out.take()
        assertTrue(
            r.keyboard.sendKey(
                KeyboardKey(down = true, delete = true, enter = false, plain = true),
            ) {
                throw AssertionError("not the terminal's key")
            },
        )
        // The keyboard's cursor then goes back to the end, where the terminal's is.
        assertEquals(
            "the selection goes",
            listOf("bs 8", "commit  one", "report 4 4 -1 -1"),
            r.out.take(),
        )
        r.editor.replace("echo one", 4)
        r.key(delete = true)
        assertEquals(listOf("bs 5", "commit  one", "report 7 7 -1 -1"), r.out.take())
        // Its key-up, at the end now, is the terminal's.
        r.key(down = false, delete = true)
        r.editor.select(0)
        r.key(delete = true)
        assertEquals("nothing before the cursor", listOf("key", "report 7 7 -1 -1"), r.out.take())
    }

    @Test
    fun anEditAwayFromTheEndGoesOutAsTheEditorsWholeChange() {
        val r = Rig("echo one")
        r.keyboard.setComposingRegion(0, 4)
        assertEquals(listOf("report 8 8 0 4"), r.out.take())
        r.keyboard.setComposingText("ECHO", "ECHO", 1)
        assertEquals(
            "the keyboard's cursor at the end",
            listOf("bs 8", "commit ECHO one", "report 8 8 0 4"),
            r.out.take(),
        )
        r.keyboard.commitText("Echo", 1)
        // Its commit too, which leaves the keyboard's cursor at the end, where the terminal's is.
        assertEquals(
            "its commit too",
            listOf("bs 7", "commit cho one", "report 8 8 -1 -1"),
            r.out.take(),
        )
        val selected = Rig("echo one")
        selected.keyboard.setSelection(0, 4)
        selected.out.take()
        selected.keyboard.commitText("ECHO", 1)
        assertEquals(listOf("bs 8", "commit ECHO one", "report 8 8 -1 -1"), selected.out.take())
        // A deletion after the cursor, counted in characters.
        val after = Rig("a😀b")
        after.editor.select(1)
        after.keyboard.deleteSurroundingTextInCodePoints(0, 1)
        assertEquals(listOf("bs 2", "commit b", "report 2 2 -1 -1"), after.out.take())
        // In characters after the cursor: a plain character, and none past the end.
        val plain = Rig("abc")
        plain.editor.select(1)
        plain.keyboard.deleteSurroundingTextInCodePoints(0, 1)
        assertEquals(listOf("bs 2", "commit c", "report 2 2 -1 -1"), plain.out.take())
        plain.editor.select(1)
        plain.keyboard.deleteSurroundingTextInCodePoints(0, 1)
        assertEquals(listOf("bs 1", "report 1 1 -1 -1"), plain.out.take())
        assertEquals("a", plain.editor.text)
        // A deletion before a composition leaves the composition, and goes out as the change.
        val composing = Rig("x")
        composing.keyboard.setComposingText("ab", "ab", 1)
        composing.out.take()
        composing.keyboard.deleteSurroundingText(1, 0)
        assertEquals(listOf("bs 3", "commit ab", "report 2 2 0 2"), composing.out.take())
        composing.keyboard.deleteSurroundingTextInCodePoints(1, 0)
        assertEquals("nothing before it", listOf("report 2 2 0 2"), composing.out.take())
    }

    @Test
    fun theKeyboardsReplayAfterEnterIsIgnored() {
        val r = Rig()
        r.keyboard.setComposingText("ls", "ls", 1)
        r.out.take()
        r.key(enter = true)
        assertEquals(listOf("key", "report 0 0 -1 -1"), r.out.take())
        assertTrue("the replay is still to come", r.model.holdsText)
        r.keyboard.commitText("ls", 1)
        assertEquals(listOf("report 0 0 -1 -1", "restart"), r.out.take())
        assertFalse(r.model.holdsText)
        assertEquals(
            "the fresh editor waits for the line",
            "",
            r.model.initialLine("$ ls", shortcut = false),
        )

        val composed = Rig()
        composed.keyboard.setComposingText("ls", "ls", 1)
        composed.key(enter = true)
        composed.out.take()
        composed.keyboard.setComposingText("ls", "ls", 1)
        assertEquals(listOf("report 0 0 -1 -1", "restart"), composed.out.take())
        assertEquals("", composed.model.initialLine("$ ls", shortcut = false))

        // A cleared composition after Enter is neither the replay nor a new word, and the line
        // waits for it.
        val cleared = Rig()
        cleared.keyboard.setComposingText("ls", "ls", 1)
        cleared.key(enter = true)
        cleared.out.take()
        cleared.model.holdSettledLine("x")
        assertEquals("not before the replay", "", cleared.editor.text)
        cleared.keyboard.setComposingText("", "", 1)
        assertEquals(listOf("report 0 0 -1 -1"), cleared.out.take())
        assertTrue("still to come", cleared.model.holdsText)

        val next = Rig()
        next.keyboard.setComposingText("ls", "ls", 1)
        next.key(enter = true)
        next.out.take()
        next.keyboard.setComposingText("cd", "cd", 1)
        assertEquals("a new word", listOf("report 2 2 0 2", "type cd"), next.out.take())

        val plain = Rig()
        plain.key(enter = true)
        plain.out.take()
        plain.keyboard.commitText("x", 1)
        assertEquals(
            "nothing composed: nothing to replay",
            listOf("commit x", "report 1 1 -1 -1"),
            plain.out.take(),
        )
        val deleted = Rig()
        deleted.keyboard.setComposingText("ls", "ls", 1)
        deleted.key(enter = true)
        deleted.out.take()
        deleted.keyboard.deleteSurroundingText(1, 0)
        assertFalse("a deletion ends the wait", deleted.model.holdsText)
    }

    @Test
    fun aShortcutsCharacterGoesOutOnceAndTheKeyboardRestarts() {
        // The shortcut mode's ASCII editor, after a sticky Ctrl.
        val r = Rig()
        r.out.ascii = true
        r.out.shortcuts = true
        r.keyboard.setComposingText("c", "c", 1)
        assertEquals(listOf("commit c", "report 0 0 -1 -1", "finishShortcut true"), r.out.take())
        r.keyboard.commitText("c", 1)
        assertEquals("its commit is the same character", listOf("report 0 0 -1 -1"), r.out.take())
        // Its editor holds nothing, the line included, which it would retype with the modifier.
        assertEquals("", r.model.initialLine("echo hi", shortcut = true))
        r.model.validate("$ echo hi", "echo hi")
        assertEquals("", r.editor.text)
        assertEquals(emptyList<String>(), r.out.take())
        // The ASCII editor without a sticky modifier any more, or with nothing composed, composes
        // as ever.
        val released = Rig()
        released.out.ascii = true
        released.keyboard.setComposingText("c", "c", 1)
        assertEquals(listOf("report 1 1 0 1", "type c"), released.out.take())
        released.out.shortcuts = true
        released.keyboard.setComposingText("", "", 1)
        assertEquals(listOf("report 0 0 -1 -1", "bs 1"), released.out.take())
        // A commit with a sticky modifier in the ordinary editor.
        val sticky = Rig()
        sticky.out.shortcuts = true
        sticky.keyboard.commitText("c", 1)
        assertEquals(
            listOf("commit c", "report 0 0 -1 -1", "finishShortcut true"),
            sticky.out.take(),
        )
        assertEquals("", sticky.editor.text)
        // A replacement there is the shortcut's character too.
        sticky.keyboard.replaceText(0, 0, "a", 1)
        assertEquals(
            listOf("commit a", "report 0 0 -1 -1", "finishShortcut true"),
            sticky.out.take(),
        )
        assertEquals("", sticky.editor.text)
    }

    @Test
    fun aLineShownWithoutItsStartStillEchoesTheWordsTypedSince() {
        // The screen may show only the line's end, its start out of view (a box scrolled, or read
        // from a row partway). A
        // tail of the editor's text as last echoed (the line it held, or its words once the screen
        // ended with them), then
        // the words typed since, is their echo: the first check takes it, so a quick next swipe
        // still finds a word before
        // the cursor.
        for (shown in listOf("cccc word1", "cc word1", " word1")) {
            val r = Rig("aaaa bbbb cccc")
            r.keyboard.commitText(" word1", 1)
            r.out.take()
            r.model.holdSettledLine(shown)
            assertEquals(
                shown,
                listOf("report ${shown.length} ${shown.length} -1 -1"),
                r.out.take(),
            )
            assertEquals(shown, r.editor.text)
            r.keyboard.commitText(" word2", 1)
            assertEquals(
                listOf("commit  word2", "report ${shown.length + 6} ${shown.length + 6} -1 -1"),
                r.out.take(),
            )
        }
        // It takes the reading's command, after what the desktop takes for a prompt.
        val prompt = Rig("cat a > cccc")
        prompt.keyboard.commitText(" word1", 1)
        prompt.model.holdSettledLine("> cccc word1", "cccc word1")
        assertEquals("cccc word1", prompt.editor.text)
        // Not where it isn't that tail, or holds only some of the words: a program wrapping the
        // newest word onto a row of
        // its own with no plugin to read it, its space on the row above, or another line.
        for (shown in listOf("  word1", "word1", "xccc word1", "cccc word0")) {
            val other = Rig("aaaa bbbb cccc")
            other.keyboard.commitText(" word1", 1)
            other.out.take()
            other.model.holdSettledLine(shown)
            assertEquals(shown, listOf("report 0 0 -1 -1", "restart"), other.out.take())
        }
        val some = Rig("aaaa bbbb cccc")
        some.keyboard.commitText(" word1", 1)
        some.keyboard.commitText(" word2", 1)
        some.out.take()
        some.model.holdSettledLine("cc word2")
        assertEquals(listOf("report 0 0 -1 -1", "restart"), some.out.take())
        // Once the screen ended with a word, it's the line's: only the words after it are typed
        // since.
        val echoed = Rig("aaaa bbbb cccc")
        echoed.keyboard.commitText(" word1", 1)
        echoed.model.holdSettledLine("aaaa bbbb cccc word1")
        echoed.keyboard.commitText(" word2", 1)
        echoed.out.take()
        echoed.model.holdSettledLine("rd1 word2")
        assertEquals(listOf("report 9 9 -1 -1"), echoed.out.take())
        assertEquals("rd1 word2", echoed.editor.text)
        // But the words since must show whole.
        val cut = Rig("aaaa bbbb cccc")
        cut.keyboard.commitText(" word1", 1)
        cut.model.holdSettledLine("aaaa bbbb cccc word1")
        cut.keyboard.commitText(" word2", 1)
        cut.out.take()
        cut.model.holdSettledLine("ord2")
        assertEquals(listOf("report 0 0 -1 -1", "restart"), cut.out.take())
        // A correction makes the keyboard's own what it rewrites: only the corrected word is typed
        // since, the words before it
        // still echoed.
        val corrected = Rig("aaaa bbbb cccc")
        corrected.keyboard.commitText(" word1", 1)
        corrected.model.holdSettledLine("aaaa bbbb cccc word1")
        corrected.keyboard.commitText(" wrod2", 1)
        corrected.model.holdSettledLine("aaaa bbbb cccc word1 wrod2")
        assertTrue(corrected.keyboard.setComposingRegion(21, 26))
        corrected.keyboard.commitText("word2", 1)
        corrected.out.take()
        corrected.model.holdSettledLine("rd1 word2")
        assertEquals(listOf("report 9 9 -1 -1"), corrected.out.take())
        // With no line held (a fresh editor's empty one, or none after a key cleared it), all the
        // words are the keyboard's:
        // only their whole echo confirms them.
        for (cleared in listOf(false, true)) {
            val none = Rig()
            if (cleared) none.key()
            none.keyboard.commitText("aaaa word1", 1)
            none.out.take()
            none.model.holdSettledLine(" word1")
            assertEquals("$cleared", listOf("report 0 0 -1 -1", "restart"), none.out.take())
        }
        // With no words since, only a composition, a tail of the line confirms nothing: the
        // composition stays, without the
        // line, as where the line moved on.
        val composing = Rig("aaaa bbbb cccc")
        composing.keyboard.setComposingText("x", "x", 1)
        composing.out.take()
        composing.model.holdSettledLine("ccccx")
        assertEquals("x", composing.editor.text)
        // Over the delete gesture's range it waits, and the desktop checks again once the range is
        // gone.
        val range = Rig("aaaa bbbb cccc")
        range.keyboard.commitText(" word1", 1)
        range.out.take()
        range.keyboard.setSelection(15, 20)
        range.model.holdSettledLine("cc word1")
        assertEquals("aaaa bbbb cccc word1", range.editor.text)
        range.out.watches = 0
        range.keyboard.setSelection(20, 20)
        assertEquals("checked again", 1, range.out.watches)
        range.model.holdSettledLine("cc word1")
        assertEquals("cc word1", range.editor.text)
    }

    @Test
    fun theSettledLineConfirmsOrDropsTheKeyboardsWords() {
        // After input, a check that a change brings may show the screen before its echo (an earlier
        // input's, on a slow
        // link, say): it changes nothing, and the desktop watches again. Once the line has been
        // unchanged a second the
        // words are checked, and with no input since, at each change.
        val r = Rig()
        r.keyboard.commitText("ls", 1)
        r.out.take()
        r.out.watches = 0
        r.model.validate("$ l", "l")
        assertEquals("a change after the input", emptyList<String>(), r.out.take())
        assertEquals("watched again", 1, r.out.watches)
        r.model.holdSettledLine("ls")
        assertEquals("echoed", emptyList<String>(), r.out.take())
        r.model.validate("$ ", "")
        assertEquals(
            "gone after it was confirmed",
            listOf("report 0 0 -1 -1", "restart"),
            r.out.take(),
        )

        val partial = Rig()
        partial.keyboard.commitText("abc", 1)
        partial.out.take()
        partial.model.holdSettledLine("ab")
        assertEquals("a slow echo", emptyList<String>(), partial.out.take())
        partial.model.validate("$ x", "x")
        assertEquals(
            "then the line moved on",
            listOf("report 0 0 -1 -1", "restart"),
            partial.out.take(),
        )
        // The held line alone isn't their echo: words with none of it go into no-echo fallback.
        val held = Rig("ls")
        held.keyboard.commitText(" -la", 1)
        held.out.take()
        held.model.holdSettledLine("ls")
        assertEquals(listOf("report 0 0 -1 -1", "noEcho"), held.out.take())
        // After input, a line without even the held line may be the screen before an edit's echo.
        val onward = Rig("ls")
        onward.keyboard.commitText(" -la", 1)
        onward.out.take()
        onward.model.validate("$ git", "git")
        assertEquals("not yet", emptyList<String>(), onward.out.take())
        onward.model.holdSettledLine("git")
        assertEquals(listOf("report 0 0 -1 -1", "restart"), onward.out.take())
        // A word re-opened in the held line is the keyboard's from then on: retyped as it was, it
        // isn't the line.
        val reopened = Rig("git")
        reopened.keyboard.setComposingRegion(0, 3)
        reopened.keyboard.setComposingText("gi", "gi", 1)
        reopened.keyboard.setComposingText("git", "git", 1)
        reopened.keyboard.finishComposingText()
        reopened.model.holdSettledLine("gi")
        assertEquals("its echo has begun", "git", reopened.editor.text)
        // Without OSC 133's marks a wrapped command is only the cursor's row: the words are checked
        // against the whole line
        // before the cursor (the third review's case).
        val wrapped = Rig()
        wrapped.keyboard.commitText("echo the quick brown fox jumps over", 1)
        wrapped.out.take()
        wrapped.model.holdSettledLine("$ echo the quick brown fox jumps over", "ver")
        assertEquals("echoed", emptyList<String>(), wrapped.out.take())
        assertEquals("echo the quick brown fox jumps over", wrapped.editor.text)
        // The review's case: the Backspace's echo arrives after the commit, and the check it brings
        // comes before the
        // commit's echo could begin. The words stay until the line has been unchanged a second.
        val pending = Rig("echo onr")
        pending.key(delete = true)
        pending.out.watches = 0
        pending.keyboard.commitText("e", 1)
        assertTrue("the commit arms the watch", pending.out.watches > 0)
        pending.out.take()
        pending.out.watches = 0
        pending.model.validate("$ echo on", "echo on")
        assertEquals("kept", emptyList<String>(), pending.out.take())
        assertEquals("watched again", 1, pending.out.watches)
        pending.model.holdSettledLine("echo one")
        assertEquals("echo one", pending.editor.text)
        assertEquals("confirmed", emptyList<String>(), pending.out.take())
        val partly = Rig("echo")
        partly.keyboard.commitText(" one", 1)
        partly.out.watches = 0
        partly.model.validate("$ echo o", "echo o")
        assertEquals(
            "not settled while partial",
            "",
            partly.model.initialLine("echo o", shortcut = false),
        )
        assertEquals("the desktop watches for the rest", 1, partly.out.watches)
        partly.model.holdSettledLine("echo one")
        assertEquals("echo one", partly.model.initialLine("echo one", shortcut = false))
        // A partial echo that stays a second unchanged has settled there, and keeps the words,
        // which may yet echo.
        val stalled = Rig("echo")
        stalled.keyboard.commitText(" one", 1)
        stalled.model.validate("$ echo o", "echo o")
        stalled.out.watches = 0
        stalled.out.take()
        stalled.model.holdSettledLine("echo o")
        assertEquals("echo o", stalled.model.initialLine("echo o", shortcut = false))
        assertEquals(emptyList<String>(), stalled.out.take())
        assertEquals("not watched again", 0, stalled.out.watches)
        assertEquals("echo one", stalled.editor.text)
        // A multi-line commit submitted the lines before its last: the editor keeps the new line,
        // whose echo may be partial.
        val lines = Rig()
        lines.keyboard.commitText("echo a\necho b", 1)
        assertEquals("echo b", lines.editor.text)
        lines.out.take()
        lines.model.holdSettledLine("echo")
        assertEquals("partial", emptyList<String>(), lines.out.take())
        lines.model.validate("$ echo b", "echo b")
        lines.model.validate("$ ", "")
        assertEquals(
            "gone after it was confirmed",
            listOf("report 0 0 -1 -1", "restart"),
            lines.out.take(),
        )
        val returned = Rig()
        returned.keyboard.commitText("echo a\recho b", 1)
        assertEquals("echo b", returned.editor.text)
        // A program that takes a bracketed paste gets the lines as one paste, none submitted, and
        // the editor keeps the last,
        // which the cursor's row shows. A line break alone is still Enter, and a shortcut's lines
        // its keys.
        val pasted = Rig()
        pasted.out.bracketed = true
        pasted.keyboard.commitText("echo a\necho b", 1)
        assertEquals(listOf("paste echo a\necho b", "report 6 6 -1 -1"), pasted.out.take())
        assertEquals("echo b", pasted.editor.text)
        pasted.model.holdSettledLine("echo b")
        assertEquals("the cursor's row confirms it", emptyList<String>(), pasted.out.take())
        assertEquals("echo b", pasted.editor.text)
        pasted.keyboard.commitText("\n", 1)
        assertEquals(listOf("commit \n", "report 0 0 -1 -1"), pasted.out.take())
        pasted.out.shortcuts = true
        pasted.keyboard.commitText("a\nb", 1)
        assertEquals(
            listOf("commit a\nb", "report 0 0 -1 -1", "finishShortcut true"),
            pasted.out.take(),
        )

        // The cursor moved on while the keyboard composed: the composition stays, without the words
        // from before.
        val moved = Rig()
        moved.keyboard.commitText("1", 1)
        moved.keyboard.setComposingText("this", "this", 1)
        moved.out.take()
        moved.model.holdSettledLine("this")
        assertEquals("a second unchanged", listOf("report 4 4 0 4"), moved.out.take())
        assertEquals("this", moved.editor.text)
        moved.keyboard.commitText("this ", 1)
        assertEquals(listOf("commit  ", "report 5 5 -1 -1"), moved.out.take())

        // A composition alone has no committed words to check.
        val composing = Rig()
        composing.keyboard.setComposingText("ab", "ab", 1)
        composing.out.take()
        composing.model.holdSettledLine("x")
        assertEquals(emptyList<String>(), composing.out.take())

        val away = Rig("echo one")
        away.keyboard.commitText("x", 1)
        away.keyboard.setComposingRegion(0, 4)
        away.out.take()
        away.model.holdSettledLine("y")
        assertEquals(
            "a composition away from the end goes too",
            listOf("report 0 0 -1 -1", "restart"),
            away.out.take(),
        )
    }

    @Test
    fun aFreshEditorWaitsForTheLineAndThenHoldsIt() {
        val model = TerminalKeyboardModel()
        assertEquals("echo hi", model.initialLine("echo hi", shortcut = false))
        assertNull("a plain editor", model.connect(null, null, ""))
        assertFalse(model.holdsText)
        model.reset()
        model.validate("$ ", "")
        model.holdSettledLine("")
        model.awaitLine()
        assertEquals(
            "a shortcut's key may change the line",
            "",
            model.initialLine("echo hi", shortcut = false),
        )
        val editor = FakeImeEditor()
        val out = Output()
        val keyboard = model.connect(editor, out, "")!!
        model.holdSettledLine("echo hi")
        assertEquals(listOf("report 7 7 -1 -1"), out.take())
        assertEquals("echo hi", editor.text)
        assertEquals("echo hi", model.initialLine("echo hi", shortcut = false))
        assertEquals(
            "a shortcut's editor holds nothing",
            "",
            model.initialLine("echo hi", shortcut = true),
        )
        model.holdSettledLine("echo hi")
        model.validate("$ echo hi", "echo hi")
        assertEquals("unchanged", emptyList<String>(), out.take())
        keyboard.beginBatchEdit()
        model.holdSettledLine("echo")
        assertEquals("not in a batch", "echo hi", editor.text)
        keyboard.commitText("!", 1)
        model.holdSettledLine("echo hi")
        model.holdSettledLine("echo hi")
        assertEquals("nor are its words checked there", "echo hi!", editor.text)
        keyboard.endBatchEdit()
        out.take()
        model.holdSettledLine("echo hi")
        assertEquals(
            "a second unchanged after them: none of their echo came, so they drop into no-echo",
            listOf("report 0 0 -1 -1", "noEcho"),
            out.take(),
        )
        model.reset()
        assertEquals("", editor.text)
        model.awaitLine()
        model.validate("$ a", "a")
        assertEquals(
            "a change after input may show the screen before its echo",
            "",
            model.initialLine("a", shortcut = false),
        )
        model.holdSettledLine("a")
        assertEquals(
            "a second unchanged, so settled",
            "a",
            model.initialLine("a", shortcut = false),
        )
    }

    @Test
    fun theChecksReachTheEditorTheKeyboardCalls() {
        // The platform can make a connection and drop it unused (its start overtaken by another on
        // a busy system): the
        // keyboard stays on its own editor. Unless the checks follow the keyboard there, that
        // editor keeps the words of
        // lines the shell has cleared.
        val r = Rig()
        r.keyboard.commitText("echo", 1)
        r.model.holdSettledLine("echo")
        val dropped = FakeImeEditor()
        val droppedOut = Output()
        r.model.connect(dropped, droppedOut, "echo")
        r.out.take()
        r.model.validate("", "")
        assertEquals(
            "the shell cleared its line: the check reached the dropped editor",
            listOf("report 0 0 -1 -1"),
            droppedOut.take(),
        )
        assertEquals("echo", r.editor.text)
        // The keyboard's next call, on its own editor: the adapter has the checks follow it there,
        // and the line checked
        // again. The keyboard's words go.
        assertFalse(r.model.follow(r.keyboard))
        assertTrue(r.model.follow(r.keyboard))
        r.model.awaitLine()
        r.keyboard.finishComposingText()
        r.out.take()
        r.model.holdSettledLine("")
        assertEquals(listOf("report 0 0 -1 -1", "restart"), r.out.take())
        assertEquals("", r.editor.text)
        assertEquals(
            "the dropped editor hears nothing more",
            emptyList<String>(),
            droppedOut.take(),
        )

        // Words the line shows stay.
        val kept = Rig("echo")
        kept.model.connect(FakeImeEditor(), Output(), "echo")
        assertFalse(kept.model.follow(kept.keyboard))
        kept.model.awaitLine()
        kept.keyboard.commitText(" hi", 1)
        kept.out.take()
        kept.model.holdSettledLine("echo hi")
        assertEquals(emptyList<String>(), kept.out.take())
        assertEquals("echo hi", kept.editor.text)
    }

    @Test
    fun theEditorKeepsTheLinesEnd() {
        val long = "x".repeat(1030)
        assertEquals(1024, editableTail(long).length)
        assertEquals("short", editableTail("short"))
        assertEquals(
            "never from inside a surrogate pair",
            "😀".repeat(511) + "x",
            editableTail("😀".repeat(512) + "x"),
        )
        val r = Rig()
        r.keyboard.commitText(long, 1)
        assertEquals(listOf("commit $long", "report 1024 1024 -1 -1"), r.out.take())
        assertEquals(1024, r.editor.text.length)
        r.keyboard.commitText("😀".repeat(512) + "x", 1)
        assertEquals("😀".repeat(511) + "x", r.editor.text)
        // The line the editor held loses what the bound takes from its start, so words past it
        // whose echo has begun stay.
        val held = Rig(long.take(1024))
        held.keyboard.commitText("雪 ", 1)
        held.keyboard.commitText(long.take(1024), 1)
        held.out.take()
        held.model.holdSettledLine("${long.take(1024)}雪 xxx")
        assertEquals("begun", emptyList<String>(), held.out.take())
        assertEquals(long.take(1024), held.editor.text)
    }

    @Test
    fun theModelDoesNotCountOnTheEditorsSelectionOrEdits() {
        // The platform's editor always has a selection, but without one the model edits at the end.
        val r = Rig("echo")
        r.editor.selectionStart = -1
        r.editor.selectionEnd = -1
        r.keyboard.commitText("x", 1)
        assertEquals(listOf("commit x", "report 5 5 -1 -1"), r.out.take())
        // A region or a move the editor refuses changes nothing, and the keyboard hears nothing.
        r.editor.refuses = true
        assertFalse(r.keyboard.setComposingRegion(0, 4))
        assertFalse(r.keyboard.setSelection(2, 2))
        assertEquals(emptyList<String>(), r.out.take())
        assertEquals(5, r.editor.selectionStart)
    }

    @Test
    fun aMonitoringKeyboardHearsEveryChange() {
        // SwiftKey monitors the extracted text, and won't ask for it again.
        val r = Rig()
        r.keyboard.monitor(7)
        r.keyboard.commitText("a", 1)
        assertEquals(listOf("commit a", "report 1 1 -1 -1", "push 7"), r.out.take())
    }

    @Test
    fun wrapContextRefreshIsSilentAndKeepsThePrecedingWordForTheKeyboard() {
        val r = Rig("hello")
        r.out.take()
        r.model.holdSettledLine("$ hello", "hello")
        assertEquals("hello", r.editor.text)
        assertEquals(emptyList<String>(), r.out.take())
        // Gboard, not the app, decides spacing: forward exactly the commit in either case.
        r.keyboard.commitText(" world", 1)
        assertEquals("hello world", r.editor.text)
        assertEquals(1, r.out.take().count { it == "commit  world" })
        val noSpace = Rig("hello")
        noSpace.out.take()
        noSpace.keyboard.commitText("世界", 1)
        assertEquals("hello世界", noSpace.editor.text)
        assertEquals(1, noSpace.out.take().count { it == "commit 世界" })
        r.model.holdSettledLine("$ hello world", "hello world")
        r.out.take()
        r.keyboard.deleteSurroundingText(6, 0)
        assertEquals("hello", r.editor.text)
        assertTrue(r.out.take().contains("bs 6"))
        // An ambiguous explicit-row redraw remains a mismatch, not permission to join unknown TUI
        // rows.
        r.model.holdSettledLine("lo", "lo")
        assertEquals("lo", r.editor.text)
    }

    @Test
    fun noEchoAndMaskedEchoSwitchOutOfFullEditorInsteadOfLoopingRestarts() {
        // Pure -echo after a settled wait on committed text signals noEcho, not restart.
        val pure = Rig("Secret: ")
        pure.keyboard.commitText("s3cr3t", 1)
        pure.out.take()
        pure.model.holdSettledLine("Secret: ", "Secret: ")
        assertEquals(listOf("report 0 0 -1 -1", "noEcho"), pure.out.take())
        assertEquals("", pure.editor.text)

        // Masked echo (*, bullet, middle dot) signals noEcho rather than looping restarts.
        for (mask in listOf("***", "\u2022\u2022\u2022", "\u00b7\u00b7\u00b7")) {
            val masked = Rig("Secret: ")
            masked.keyboard.commitText("abc", 1)
            masked.out.take()
            masked.model.holdSettledLine("Secret: $mask", "Secret: $mask")
            assertEquals("mask $mask", listOf("report 0 0 -1 -1", "noEcho"), masked.out.take())
        }

        // Un-echoed composition after the settled wait (including leading space or `*` matching
        // the prompt or mask) also triggers noEcho so Gboard does not buffer a password.
        for ((prompt, text, screen) in
            listOf(
                Triple("Secret: ", "myPass", "Secret: "),
                Triple("Secret: ", " word", "Secret: "),
                Triple("Passwort: ", "*secret", "Passwort: *******"),
            )) {
            val composing = Rig(prompt)
            composing.keyboard.setComposingText(text, text, 1)
            composing.out.take()
            composing.model.holdSettledLine(screen, screen)
            assertEquals(
                "composing $text on $screen",
                listOf("report 0 0 -1 -1", "noEcho"),
                composing.out.take(),
            )
        }
        // Literal mask composition that actually echoed stays in the full editor.
        val literalStars = Rig("echo ")
        literalStars.keyboard.setComposingText("***", "***", 1)
        literalStars.out.take()
        literalStars.model.holdSettledLine("echo ***", "echo ***")
        assertEquals(emptyList<String>(), literalStars.out.take())

        // Post-change validate (fromWait = false) after a partial echo cleared back to `$ ` still
        // restarts rather than falsely switching to no-echo mode.
        val partialCleared = Rig("")
        partialCleared.keyboard.commitText("abc", 1)
        partialCleared.out.take()
        partialCleared.model.holdSettledLine("$ ab", "ab")
        assertEquals(emptyList<String>(), partialCleared.out.take())
        partialCleared.model.validate("$ ", "")
        assertEquals(listOf("report 0 0 -1 -1", "restart"), partialCleared.out.take())

        // Changed empty prompt (unchanged = false) restarts instead of treating "" as no-echo.
        val promptChanged = Rig("")
        promptChanged.keyboard.commitText("abc", 1)
        promptChanged.out.take()
        promptChanged.model.holdSettledLine("host2$ ", "", unchanged = false)
        assertEquals(listOf("report 0 0 -1 -1", "restart"), promptChanged.out.take())

        // Unchanged screen after a reset (typing immediately after Enter into a bare no-echo
        // prompt before hold runs) triggers noEcho when unchanged = true.
        val immediate = Rig()
        immediate.key(enter = true)
        immediate.keyboard.commitText("secret", 1)
        immediate.out.take()
        immediate.model.holdSettledLine("Secret: ", "Secret: ", unchanged = true)
        assertEquals(listOf("report 0 0 -1 -1", "noEcho"), immediate.out.take())

        // Confirmed echo that later disappears (external line change) keeps using restart.
        val confirmed = Rig("echo ")
        confirmed.keyboard.commitText("hi", 1)
        confirmed.out.take()
        confirmed.model.holdSettledLine("echo hi", "echo hi")
        assertEquals(emptyList<String>(), confirmed.out.take())
        confirmed.model.validate("$ ", "")
        assertEquals(listOf("report 0 0 -1 -1", "restart"), confirmed.out.take())
    }
}
