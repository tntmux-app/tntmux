package com.tntmux.programs

import com.tntmux.core.testing.TextScreen
import com.tntmux.core.testing.TextSelection
import com.tntmux.core.testing.cellsOf
import com.tntmux.core.testing.wide
import com.tntmux.terminal.api.ProgramInput
import com.tntmux.terminal.api.ProgramInput.Generic
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests the shared screen readers and each plugin's wrap model, on screens drawn as the programs
 * draw them. Each screen is drawn with its plugin's wrap model, which the recordings check against
 * the real program.
 */
class ProgramScreensTest {
    // Reads a Codex box, 20 columns wide unless [columns] says otherwise, with its text in columns
    // 2 to 18 and its
    // margin in the last column. The cursor is at the end of the last row, in cells.
    private fun box(
        vararg lines: String,
        columns: Int = 20,
        row: Int = lines.size - 1,
        column: Int = width(lines.last()),
    ) =
        Codex.input(
            TextScreen(lines.toList(), columns, cursorRow = row, cursorColumn = column, ::wide),
        )

    private fun line(text: String) = ProgramInput.Line(text)

    // Returns the number of cells that [text] takes.
    private fun width(text: String) =
        text.codePoints().toArray().sumOf { wide(String(Character.toChars(it))) }

    @Test
    fun boxRowsJoinAsTheProgramWrappedThem() {
        assertEquals(line("hello"), box("› hello"))
        assertEquals("an empty box", line(""), box("› ", column = 2))
        assertEquals(
            "a wrap at a space",
            line("the quick brown fox jumps"),
            box("› the quick brown", "  fox jumps"),
        )
        assertEquals(
            "only what is before the cursor",
            line("one two three fo"),
            box("› one two three", "  four five", column = 4),
        )
        assertEquals(
            "a long word fills its rows",
            line("abcdefghijklmnopqrstu now"),
            box("› abcdefghijklmnopq", "  rstu now"),
        )
        assertEquals(
            "a full row of words wrapped at a space",
            line("the quick brownie fox"),
            box("› the quick brownie", "  fox"),
        )
        assertEquals(
            "a full row's insertion row",
            line("the quick brownie"),
            box("› the quick brownie", "  ", column = 2),
        )
        assertEquals(
            "a space typed after a full row shows",
            line("the quick brownie "),
            box("› the quick brownie", "   ", column = 3),
        )
        assertEquals(
            "a long word's insertion row",
            line("abcdefghijklmnopq"),
            box("› abcdefghijklmnopq", "  ", column = 2),
        )
        assertEquals(
            "the margin's scroll mark isn't text",
            line("the quick brown fox"),
            box("› the quick brown  ↑", "  fox"),
        )
        assertEquals(
            "the nearest prompt above the cursor",
            line("the quick brown fox"),
            box("› old message", "", "› the quick brown", "  fox"),
        )
        assertEquals(
            "an empty first row, where the line starts with a space",
            line(" abcdefghijklmnopqrstu"),
            box("› ", "  abcdefghijklmnopq", "  rstu"),
        )
        assertEquals("the input since its last line break", line("there"), box("› hi", "  there"))
        assertEquals(
            "two spaces at a wrap",
            line("Please run the whole test suite.  Then fix it"),
            box("› Please run the whole test suite.", "  Then fix it", columns = 40),
        )
        assertEquals(
            "the cursor at the end of a full line, on its insertion row, with a line below",
            line("Please review this pull request today"),
            box(
                "› Please review this pull request today",
                "  ",
                "  Thanks",
                columns = 40,
                row = 1,
                column = 2,
            ),
        )
        // A program redraws its spinner while its box stays the same, and the box isn't read again.
        val spinner = { frame: String ->
            TextScreen(listOf(frame, "› the quick brown", "  fox"), 20, 2, 5)
        }
        assertSame(Codex.input(spinner("⠋ working")), Codex.input(spinner("⠙ working")))
    }

    @Test
    fun aTallBoxReadsOnlyItsLastMaxBoxRows() {
        val text = (0 until 70).joinToString(" ") { "word%02d".format(it) }
        val rows = rows(Codex.box, text, 17)
        val lines = rows.mapIndexed { at, it -> (if (at == 0) "› " else "  ") + it }
        assertEquals(35, rows.size)
        assertEquals(
            line(rows.drop(rows.size - MAX_BOX_ROWS).joinToString(" ")),
            box(*lines.toTypedArray()),
        )
    }

    @Test
    fun codexBreaksWithNoSpaceWhereTextwrapDoes() {
        // As the URL recording shows, and as textwrap's hyphen splitter and Unicode's line breaking
        // do.
        assertEquals(
            line("https://example.com/the/quick/brown/fox"),
            box("› https://", "  example.com/the/", "  quick/brown/fox"),
        )
        assertEquals(line("tell me a well-known"), box("› tell me a well-", "  known"))
        assertEquals(
            "a hyphen with a space before it is a word's own",
            line("one two three - four"),
            box("› one two three -", "  four"),
        )
        assertEquals(
            "or with no letter after it",
            line("abc def ghij-(klm)"),
            box("› abc def", "  ghij-(klm)"),
        )
        assertEquals(
            "beside an emoji",
            line("the quick brownie😀 fox"),
            box("› the quick brownie", "  😀 fox"),
        )
        assertEquals(
            "a symbol is no ideograph",
            line("the price is 5 € now"),
            box("› the price is 5 €", "  now"),
        )
        // (Nerd Fonts' git icon, U+F02A2, past the emoji blocks.)
        assertEquals(
            "nor is an icon font's glyph an emoji",
            line("the quick brownie 󰊢 git"),
            box("› the quick brownie", "  󰊢 git"),
        )
        assertEquals(
            "a slash before a digit is a space's",
            line("abc def ghi jk 1/ 2"),
            box("› abc def ghi jk 1/", "  2"),
        )
        assertEquals(
            "so a date wraps whole",
            line("abc def ghijk 12/345"),
            box("› abc def ghijk", "  12/345"),
        )
        assertEquals(
            "a full row it could break at its slashes wrapped at a space",
            line("aaaa/bbbb/cccc/dd now"),
            box("› aaaa/bbbb/cccc/dd", "  now"),
        )
        assertEquals(
            "after a slash before a symbol",
            line("please look in the node_modules/@types/react for it"),
            box("› please look in the node_modules/", "  @types/react for it", columns = 40),
        )
        assertEquals(
            "after a dash",
            line("the quick brown—fox jumps"),
            box("› the quick brown—", "  fox jumps"),
        )
        assertEquals(
            "or before an em dash",
            line("I think the change looks fine overall—mostly ok"),
            box("› I think the change looks fine overall", "  —mostly ok", columns = 40),
        )
        assertEquals(
            "though not between two",
            line("中文里常用破折号——就像这样——来表示转折"),
            box("› 中文里常用破折号——就像这样", "  ——来表示转折", columns = 30),
        )
        // Each ideograph takes two cells: eight fit a row of 17, with the last cell empty.
        assertEquals("between ideographs", line("雪が降る日は静かな町を歩いて"), box("› 雪が降る日は静か", "  な町を歩いて"))
        assertEquals(
            "never before a small kana",
            line("雪が降る日は静かな町を歩いて帰りましょう"),
            box("› 雪が降る日は静か", "  な町を歩いて帰り", "  ましょう"),
        )
        assertEquals(
            "a space typed after an ideograph",
            line("一二三四五六七八 "),
            box("› 一二三四五六七八 ", "  ", column = 2),
        )
        assertEquals(
            "never before an exclamation mark",
            line("the weather today is great and 좋네요! ok"),
            box("› the weather today is great and 좋네", "  요! ok", columns = 40),
        )
        assertEquals(
            "nor a full-width question mark",
            line("please see the 雪が降る日は静かですか？ ok"),
            box("› please see the 雪が降る日は静かです", "  か？ ok", columns = 40),
        )
        assertEquals(
            "nor an ideographic space, after which it breaks",
            line("今日は　とても良い天気ですね　明日は　雨が降るそうです　傘を持って行きましょう"),
            box("› 今日は　とても良い天気ですね　明日", "  は　雨が降るそうです　傘を持って行き", "  ましょう", columns = 40),
        )
    }

    // Reads a Claude Code box, with its text in columns 2 to [columns] - 3 and its margin in the
    // last two columns.
    private fun claude(
        vararg lines: String,
        columns: Int = 20,
        row: Int = lines.size - 1,
        column: Int = width(lines.last()),
    ) =
        ClaudeCode.input(
            TextScreen(lines.toList(), columns, cursorRow = row, cursorColumn = column, ::wide),
        )

    @Test
    fun claudeCodeBreaksALongWordWhereItStarts() {
        // As the recordings of a URL, a hash, a hyphenated run, and CJK show: each is broken where
        // it starts, after the
        // words before it, and nowhere else but at spaces.
        assertEquals(
            line("see https://example.com/x now"),
            claude("❯ see https://exam", "  ple.com/x now"),
        )
        assertEquals(
            line("a state-of-the-art-and-up now"),
            claude("❯ a state-of-the-a", "  rt-and-up now"),
        )
        assertEquals(
            "a word ending at the edge that a row holds with the next",
            line("see abcdefghijkl mn"),
            claude("❯ see abcdefghijkl", "  mn"),
        )
        assertEquals(
            "one longer than a row with the next reads as one",
            line("see abcdefghijklmnopqrst now"),
            claude("❯ see abcdefghijkl", "  mnopqrst now"),
        )
        // Each ideograph takes two cells: at 21 columns, eight fit a row of 17, with the last cell
        // empty.
        assertEquals(
            "ideographs that leave the row's last cell empty",
            line("雪が降る日は静かな町を歩いて帰りましょう now"),
            claude("❯ 雪が降る日は静か", "  な町を歩いて帰り", "  ましょう now", columns = 21),
        )
        assertEquals(
            "a long word after an odd one",
            line("do 雪が降る日は静かな町を歩いて帰りましょう"),
            claude("❯ do 雪が降る日は", "  静かな町を歩いて", "  帰りましょう"),
        )
    }

    @Test
    fun claudeCodeHidesTheSpaceCarriedPastAFullRow() {
        // wrap-ansi starts the next row with the space, and Claude Code draws that row without its
        // leading spaces.
        assertEquals(
            "a full row of words, then a word",
            line("the quick fox is here"),
            claude("❯ the quick fox is", "  here"),
        )
        assertEquals(
            "a space typed after a full row",
            line("the quick fox is "),
            claude("❯ the quick fox is", "  "),
        )
        assertEquals(
            "a box with no prompt of its own is generic",
            Generic,
            claude("› the quick", "  fox"),
        )
        assertEquals("a line's first row keeps its spaces", line(" two"), claude("❯ one", "   two"))
        assertEquals(
            "so code pasted keeps its indent",
            line("thanks"),
            claude(
                "❯\u00a0fix this:",
                "  def f(x):",
                "      return x + 1",
                "  thanks",
                columns = 40,
            ),
        )
        assertEquals(
            "and a nested list",
            line("- item two"),
            claude("❯\u00a0- item one", "    - nested item", "  - item two", columns = 40),
        )
        // A UUID fills a row at 40 columns: whether it starts its own row shows where a word before
        // it ended.
        assertEquals(
            "a word a row wide, moved to a row of its own",
            line("fix 123e4567-e89b-12d3-a456-426614174000 now"),
            claude("❯\u00a0fix", "  123e4567-e89b-12d3-a456-426614174000", "  now", columns = 40),
        )
        assertEquals(
            "the next row's first word tells a hidden space from none",
            line(
                "123e4567-e89b-12d3-a456-426614174000 is the request that failed, why does it retry",
            ),
            claude(
                "❯\u00a0123e4567-e89b-12d3-a456-426614174000",
                "  is the request that failed, why",
                "  does it retry",
                columns = 40,
            ),
        )
        assertEquals(
            "two spaces at a wrap",
            line("Please run the whole test suit.  Then fix it"),
            claude("❯\u00a0Please run the whole test suit.", "  Then fix it", columns = 40),
        )
        assertEquals(
            "before a long word",
            line("see the docs for this  https://example.com/docs/some/long/path/index.html"),
            claude(
                "❯\u00a0see the docs for this",
                "  https://example.com/docs/some/long/p",
                "  ath/index.html",
                columns = 40,
            ),
        )
    }

    @Test
    fun claudeCodeMovesALongWordToItsOwnRowWhenThatSavesARow() {
        assertEquals(
            line("see abcdefghijklmnopqrstuvwxyz1234"),
            claude("❯\u00a0see", "  abcdefghijklmnop", "  qrstuvwxyz1234"),
        )
        // The rows after a full row and its hidden space are read from the top, as that space
        // shifts them.
        assertEquals(
            line("the quick fox is here and there to see"),
            claude("❯\u00a0the quick fox is", "  here and there", "  to see"),
        )
        // Where a word several rows long starts decides how it's drawn, so the joins before it stay
        // open until it ends.
        // `to` joined to the path draws the first rows the same way, until the path's length moves
        // it.
        assertEquals(
            "a word rows long after a short one",
            line(
                "see https://example.com/docs to app/src/main/kotlin/com/example/app/ui/settings/advanced/AdvancedSettingsScreen.kt",
            ),
            claude(
                "❯\u00a0see https://exam",
                "  ple.com/docs to",
                "  app/src/main/kot",
                "  lin/com/example/",
                "  app/ui/settings/",
                "  advanced/Advance",
                "  dSettingsScreen.",
                "  kt",
            ),
        )
        // A word that starts a line is drawn the same however far back that line starts, unlike a
        // word joined to the
        // last word of the line before: `a` joined to the hash draws the first rows the same way.
        assertEquals(
            "a line's first word rows long",
            line("3bb0f00b5060e37adeb6ea49ed354e0dd450ecc9f ok"),
            claude(
                "❯\u00a0thanks",
                "  commit is a",
                "  3bb0f00b506",
                "  0e37adeb6ea",
                "  49ed354e0dd",
                "  450ecc9f ok",
                columns = 15,
            ),
        )
    }

    // Returns [line]'s rows as [box] wraps them [width] cells wide, with each character one cell
    // unless [cells] says
    // otherwise.
    private fun rows(
        box: InputBox,
        line: String,
        width: Int,
        cells: IntArray = IntArray(line.length) { 1 },
    ) = box.wrap.rows(line, width, cells).map { line.substring(it) }

    @Test
    fun codexWrapsAsTextwrapDoes() {
        assertEquals(
            "a run of spaces hangs",
            listOf("the quick brown", "fox"),
            rows(Codex.box, "the quick brown   fox", 17),
        )
        assertEquals(
            "spaces after a line's last word show",
            listOf("a" + " ".repeat(16), "    "),
            rows(Codex.box, "a" + " ".repeat(20), 17),
        )
        assertEquals(
            "a line break ends a row, and a full line gets an insertion row",
            listOf("abcde", "", "x"),
            rows(Codex.box, "abcde\nx", 5),
        )
        assertEquals(
            "a hyphen breaks only after a letter or digit",
            listOf("-abcd", "efgh"),
            rows(Codex.box, "-abcdefgh", 5),
        )
        assertEquals("and before one", listOf("ab-.", "cdef", ""), rows(Codex.box, "ab-.cdef", 4))
        assertEquals(
            "an opening bracket stays with what follows",
            listOf("雪", "「雪", ""),
            rows(Codex.box, "雪「雪", 4, intArrayOf(2, 2, 2)),
        )
        assertEquals(
            "a character wider than the row has one of its own",
            listOf("雪", ""),
            rows(Codex.box, "雪 ", 1, intArrayOf(2, 1)),
        )
    }

    @Test
    fun claudeCodeWrapsAsWrapAnsiDoes() {
        assertEquals(
            "a space carried past a full row, hidden",
            listOf("the quick fox is", "here"),
            rows(ClaudeCode.box, "the quick fox is here", 16),
        )
        assertEquals(
            "a long word on a row of its own where that saves one",
            listOf("see ", "abcdefghijklmnop", "qrstuvwxyz1234"),
            rows(ClaudeCode.box, "see abcdefghijklmnopqrstuvwxyz1234", 16),
        )
        assertEquals(
            "each line wrapped alone, its first row keeping its leading spaces",
            listOf("hi", "  there"),
            rows(ClaudeCode.box, "hi\n  there", 16),
        )
        assertEquals(
            "a wide character that doesn't fit moves",
            listOf("雪雪", "雪"),
            rows(ClaudeCode.box, "雪雪雪", 5, intArrayOf(2, 2, 2)),
        )
    }

    @Test
    fun ambiguousRowsReadAsTheLikeliestInput() {
        assertEquals(
            "no space where the program could break with none",
            line("abc def ghi and/or"),
            box("› abc def ghi and/", "  or"),
        )
        assertEquals(
            "a word exactly a row wide, then a space",
            line("abcdefghijklmnopqnow"),
            box("› abcdefghijklmnopq", "  now"),
        )
        assertEquals(
            "spaces at a wrap as one",
            line("the quick brown fox"),
            box("› the quick brown", "  fox"),
        )
        assertEquals(
            "the cursor drawn at the next row's start, just before a full row's hanging space",
            line("the quick brownie "),
            box("› the quick brownie", "  fox", column = 2),
        )
        assertEquals(
            "a box scrolled past its first row, the prompt on its top row",
            line("fox jumps"),
            box("› fox jumps"),
        )
        assertEquals(
            "spaces that fill a row as a line break",
            line("    "),
            box("› a                ", "      "),
        )
        assertEquals(
            "a line break where it lets the next row join with nothing",
            line("cdefg 雪"),
            claude("❯\u00a0", "  cdef", "  g 雪", columns = 8),
        )
        assertEquals(
            "and where nothing else draws the next row",
            line("next"),
            box("› abcdefghijklmnopq", "  now", "  next"),
        )
        assertEquals(
            "a word ending at the edge, then one longer than a row: a space before it rather than in it",
            line("the quick fox is https://example.com/x"),
            claude("❯\u00a0the quick fox is", "  https://example", "  .com/x"),
        )
        assertEquals(
            "the row under the cursor's tells where a long word starts",
            line("src/main/kotlin/Foo.kt to \"quoted\" https://example.c"),
            claude(
                "❯\u00a0src/main/kotlin/Foo.kt to \"quoted\"",
                "  https://example.com/someone/proje",
                "  ct/pull/987/files ok",
                columns = 38,
                row = 1,
                column = 19,
            ),
        )
        assertEquals(
            "the spaces before the cursor all show",
            line("the quick brown fox jumps over a dog  "),
            box("› the quick brown fox jumps over a dog ", "   ", columns = 40, column = 3),
        )
        // A Gemini CLI row one space short of full, then the cursor alone on the next row. A line
        // break typed there
        // draws this screen, and so do two spaces with the cursor between them: the undrawn space
        // after the cursor ends
        // the row before the first space, which is dropped. The screen reads as after the line
        // break, with the input
        // ending at the cursor.
        assertEquals(
            "the cursor at a row's start, nothing shown after it, as after a line break",
            line(""),
            gemini(" > the quick fox", "   ", column = 3),
        )
    }

    // These read Gemini CLI's and Copilot CLI's prompt boxes on a screen 20 columns wide, where
    // their text takes
    // columns 3 to 16 and 2 to 16.
    private fun gemini(
        vararg lines: String,
        row: Int = lines.size - 1,
        column: Int = width(lines.last()),
    ) =
        GeminiCli.input(
            TextScreen(lines.toList(), 20, cursorRow = row, cursorColumn = column, ::wide),
        )

    private fun copilot(
        vararg lines: String,
        columns: Int = 20,
        row: Int = lines.size - 1,
        column: Int = width(lines.last()),
    ) =
        CopilotCli.input(
            TextScreen(lines.toList(), columns, cursorRow = row, cursorColumn = column, ::wide),
        )

    private fun agy(
        vararg lines: String,
        columns: Int = 20,
        row: Int = lines.size - 1,
        column: Int = width(lines.last()),
    ) =
        Agy.input(
            TextScreen(lines.toList(), columns, cursorRow = row, cursorColumn = column, ::wide),
        )

    @Test
    fun agyWrapsAtUnicodeSpacesAndFlushesLongWordsToTheirOwnRow() {
        assertEquals(line("hello"), agy("> hello"))
        assertEquals("an empty box", line(""), agy("> ", column = 2))
        assertEquals(
            "a wrap at a space",
            line("the quick brown fox jumps"),
            agy("> the quick brown", "  fox jumps"),
        )
        assertEquals(
            "a long word starts on its own row even when splitting takes three rows",
            line("a " + "x".repeat(18)),
            agy("> a", "  " + "x".repeat(17), "  x"),
        )
        assertEquals(
            "a space after a full row starts the next row",
            line("a".repeat(17) + " "),
            agy("> " + "a".repeat(17), "   ", column = 3),
        )
        assertEquals(
            "a space and word after a full row keep the leading space on the next row",
            line("a".repeat(17) + " b"),
            agy("> " + "a".repeat(17), "   b"),
        )
        assertEquals(
            "two spaces split across a full row keep the second space on the next row",
            line("a".repeat(16) + "  b"),
            agy("> " + "a".repeat(16), "   b"),
        )
        assertEquals(
            "two spaces fitting a row leave the next word unindented",
            line("a".repeat(15) + "  b"),
            agy("> " + "a".repeat(15), "  b"),
        )
        assertEquals(
            "ideographic spaces break words and stay at the row end",
            line("今日は\u3000とても良い天気ですね\u3000明日晴れ\u3000雨"),
            agy("> 今日は\u3000", "  とても良い天気で", "  すね\u3000明日晴れ\u3000", "  雨"),
        )
        assertEquals("leading spaces on a line show", line("  there"), agy("> hi", "    there"))
        assertEquals(
            "wide characters break on cell bounds",
            line("雪が降る日は静かな町を歩く"),
            agy("> 雪が降る日は静か", "  な町を歩く"),
        )
        assertEquals(
            "narrow width and zero-width guard",
            listOf("abc"),
            rows(Agy.box, "abc", 0),
        )
        assertEquals(
            "a 1-cell row takes a wide character with combining mark without splitting",
            listOf("雪\u0301", "a"),
            rows(Agy.box, "雪\u0301a", 1, intArrayOf(2, 0, 1)),
        )
        assertEquals(
            "combining mark on a space stays with the space",
            listOf("a \u0301", "b"),
            rows(Agy.box, "a \u0301b", 2, intArrayOf(1, 1, 0, 1)),
        )
        assertEquals(
            "tab and trailing-space overflow",
            listOf("ab\t", " c"),
            rows(Agy.box, "ab\t c", 3),
        )
        val rule = "─".repeat(20)
        assertTrue(Agy.recognises(TextScreen(listOf(rule, "> hello", rule), 20, 1, 7)))
        assertFalse(Agy.recognises(TextScreen(listOf("header", "> hello", rule), 20, 1, 7)))
        assertFalse(Agy.recognises(TextScreen(listOf(rule, "> hello", "footer"), 20, 1, 7)))
        assertFalse(Agy.recognises(TextScreen(listOf(rule, "> hello", rule), 20, 1, 1)))
    }

    @Test
    fun geminiCliDropsASpaceAtEachWrap() {
        assertEquals(
            line("the quick brown fox jumps over"),
            gemini(" > the quick", "   brown fox", "   jumps over"),
        )
        assertEquals(
            "a long word on rows of its own, cut where they're full",
            line("see abcdefghijklmnopqrstuvwxyz"),
            gemini(" > see", "   abcdefghijklmn", "   opqrstuvwxyz"),
        )
        assertEquals("a line's leading spaces show", line("  there"), gemini(" > hi", "     there"))
        assertEquals("wide characters", line("雪が降る日は静かな町を歩く"), gemini(" > 雪が降る日は静", "   かな町を歩く"))
        assertEquals(
            "the cursor at a row's start, where the next row starts",
            line("the quick "),
            gemini(" > the quick", "   brown fox", column = 3),
        )
        assertEquals(
            "a word exactly a row wide, then a space, as no space",
            line("abcdefghijklmnnow"),
            gemini(" > abcdefghijklmn", "   now"),
        )
        assertEquals(
            "a row's last word, moved on as the space after it didn't fit, with one space",
            line("fix it quickly abcdefghij"),
            gemini(" > fix it", "   quickly", "   abcdefghij"),
        )
    }

    @Test
    fun copilotCliWrapsWordsAndPlacesFullRowsForItsCursor() {
        assertEquals(line("the quick brown fox"), copilot("❯ the quick brown", "  fox"))
        assertEquals(
            "a long word cut where a row fills when moving saves no rows",
            line("see abcdefghijklmnopqrstuvwxyz"),
            copilot("❯ see abcdefghijk", "  lmnopqrstuvwxyz"),
        )
        assertEquals(
            "a long word moved to its own row when that saves a row",
            line("the quick br abcdefghijklmnopqr"),
            copilot("❯ the quick br", "  abcdefghijklmno", "  pqr"),
        )
        assertEquals(
            "a word rows long after a short one uses WholeWords state",
            line(
                "see https://example.com/docs to app/src/main/kotlin/com/example/app/ui/settings/advanced/AdvancedSettingsScreen.kt",
            ),
            copilot(
                "❯ see https://examp",
                "  le.com/docs to",
                "  app/src/main/kotl",
                "  in/com/example/ap",
                "  p/ui/settings/adv",
                "  anced/AdvancedSet",
                "  tingsScreen.kt",
                columns = 22,
            ),
        )
        assertEquals(
            "a full multi-row URL followed by a word keeps the URL unbroken",
            line(
                "see https://example.com/the/quick/brown/fox/jumps/over/the/lazy/dog/while/the/cat/sleeps/by/the/warm/fire now",
            ),
            copilot(
                "❯ see https://example.com/the/quick/b",
                "  rown/fox/jumps/over/the/lazy/dog/wh",
                "  ile/the/cat/sleeps/by/the/warm/fire",
                "  now",
                columns = 40,
            ),
        )
        assertEquals("a line's leading spaces show", line("  there"), copilot("❯ hi", "    there"))
        assertEquals(
            "the cursor's space after a full row, on a row of its own",
            line("abcdefghijklmno"),
            copilot("❯ abcdefghijklmno", "  ", column = 2),
        )
        assertEquals(
            "a full row with spaces still keeps its last word and moves the cursor below",
            line("the quick brown"),
            copilot("❯ the quick brown", "  ", column = 2),
        )
    }

    // Reads Copilot CLI's rail box as Copilot CLI draws it in a tile, 20 columns wide, with its
    // text in columns 2 to
    // 18. The cursor is on the last row, after its text.
    private fun rail(
        vararg rows: String,
        above: List<String> = listOf("header"),
        row: Int = above.size + rows.size,
        column: Int = 2 + width(rows.last()),
    ) =
        CopilotCli.input(
            TextScreen(
                above +
                    listOf("╻" + "▄".repeat(19)) +
                    rows.map { "┃ $it" } +
                    listOf("╹" + "▀".repeat(19), "footer"),
                20,
                cursorRow = row,
                cursorColumn = column,
                ::wide,
            ),
        )

    @Test
    fun copilotCliReadsItsRailBoxWhereItKnowsTheBackground() {
        assertEquals(line("the quick brown fox"), rail("the quick brown", "fox"))
        assertEquals(
            "only what is before the cursor",
            line("the quick b"),
            rail("the quick brown", "fox", row = 2, column = 13),
        )
        assertEquals(
            "with a row below",
            line("the "),
            rail("the quick brown", "fox", row = 2, column = 6),
        )
        assertEquals(
            "a long word cut where a row fills when moving saves no rows",
            line("see abcdefghijklmnopqrstuvwxyz"),
            rail("see abcdefghijklm", "nopqrstuvwxyz"),
        )
        assertEquals("after a line break", line("there"), rail("hi", "there"))
        assertEquals(
            "after a blank line, its row marked too",
            line("world"),
            rail("hello", "", "world"),
        )
        assertEquals("an empty box", line(""), rail("", column = 2))
        assertEquals("at the screen's top", line("hello"), rail("hello", above = emptyList()))
    }

    @Test
    fun geminiCliAndCopilotCliWrapAsTheirEditorsDo() {
        assertEquals(
            "Gemini CLI: one space dropped at a wrap",
            listOf("the quick", "brown"),
            rows(GeminiCli.box, "the quick brown", 10),
        )
        assertEquals(
            "Gemini CLI: the break space fitting too",
            listOf("the", "quick", "brown"),
            rows(GeminiCli.box, "the quick brown", 9),
        )
        assertEquals(
            "Gemini CLI: the others kept, at the row's end and the next's start",
            listOf("aaaa ", "   ", "bbb"),
            rows(GeminiCli.box, "aaaa      bbb", 6),
        )
        assertEquals(
            "Gemini CLI: a full row's next space dropped too",
            listOf("abcdef", "gh"),
            rows(GeminiCli.box, "abcdef gh", 6),
        )
        assertEquals(
            "Gemini CLI: a line break, and an empty line",
            listOf("ab", "", "c"),
            rows(GeminiCli.box, "ab\n\nc", 6),
        )
        assertEquals(
            "Gemini CLI: a wide character that doesn't fit moves",
            listOf("雪雪", "雪"),
            rows(GeminiCli.box, "雪雪雪", 5, intArrayOf(2, 2, 2)),
        )
        assertEquals(
            "Copilot CLI: a long word breaks in place when moving saves no rows",
            listOf("a abcdefghijklmnopqrstuvwxyz01", "23456789"),
            rows(CopilotCli.box, "a abcdefghijklmnopqrstuvwxyz0123456789", 30),
        )
        assertEquals(
            "Copilot CLI: a long word moves to its own row when that saves a row",
            listOf("the quick brown fox jumps ", "abcdefghijklmnopqrstuvwxyz0123", "45678"),
            rows(
                CopilotCli.box,
                "the quick brown fox jumps abcdefghijklmnopqrstuvwxyz012345678",
                30,
            ),
        )
        assertEquals(
            "Copilot CLI: a word that fits on a row moves even past 20 characters",
            listOf("a ", "abcdefghijklmnopqrstuvwxy", ""),
            rows(CopilotCli.box, "a abcdefghijklmnopqrstuvwxy", 25),
        )
        assertEquals(
            "Copilot CLI: a tab at fill breaks back at an earlier space rather than hanging",
            listOf("a ", "bc\t", "def"),
            rows(CopilotCli.box, "a bc\tdef", 4),
        )
        assertEquals(
            "Copilot CLI: a combining mark on a space stays attached to its space",
            listOf("ab", " \u0301c", "d"),
            rows(CopilotCli.box, "ab \u0301cd", 2, intArrayOf(1, 1, 1, 0, 1, 1)),
        )
        assertEquals(
            "Copilot CLI: a real space at the right edge hangs on its row",
            listOf("the quick ", "brown"),
            rows(CopilotCli.box, "the quick brown", 9),
        )
        assertEquals(
            "Copilot CLI: a line filling its row puts the cursor on an empty row",
            listOf("the quick", ""),
            rows(CopilotCli.box, "the quick", 9),
        )
        assertEquals(
            "Copilot CLI: a break after a tab",
            listOf("ab\t", "cdefgh", ""),
            rows(CopilotCli.box, "ab\tcdefgh", 6),
        )
        assertEquals(
            "Copilot CLI: a wide character that doesn't fit moves",
            listOf("雪雪", "雪"),
            rows(CopilotCli.box, "雪雪雪", 5, intArrayOf(2, 2, 2)),
        )
        assertEquals(
            "Copilot CLI: a row too narrow for a character takes it",
            listOf("雪", "a", ""),
            rows(CopilotCli.box, "雪a", 1, intArrayOf(2, 1)),
        )
        assertEquals(
            "Copilot CLI: and the marks on it",
            listOf("雪\u0301", "a", ""),
            rows(CopilotCli.box, "雪\u0301a", 1, intArrayOf(2, 0, 1)),
        )
        assertEquals(
            "Copilot CLI: and at the line's end",
            listOf("雪", ""),
            rows(CopilotCli.box, "雪", 1, intArrayOf(2)),
        )
        assertEquals(
            "Copilot CLI: no cells, the input whole",
            listOf("a\nb"),
            rows(CopilotCli.box, "a\nb", 0),
        )
    }

    // Reads OpenCode's box on a screen 20 columns wide. Its bar is in column [bar], and each of
    // [rows] starts `pad + 1` cells right of it and is [textWidth] cells wide. Bar rows with no
    // text come before and after them, then the agent's row (indented by [pad]) and the bottom
    // edge. The cursor is on the last row, after its text.
    private fun opencode(
        vararg rows: String,
        bar: Int = 2,
        pad: Int = 2,
        textWidth: Int = 11,
        row: Int = rows.size,
        column: Int = bar + 1 + pad + width(rows.last()),
    ): ProgramInput {
        val gutter = " ".repeat(bar) + "┃"
        val margin = " ".repeat(pad)
        val lines =
            listOf(gutter) +
                rows.map { "$gutter$margin$it" } +
                listOf(
                    gutter,
                    "$gutter${margin}Build",
                    " ".repeat(bar) + "╹" + "▀".repeat(textWidth + 2 * pad),
                )
        return OpenCode.input(TextScreen(lines, 20, cursorRow = row, cursorColumn = column, ::wide))
    }

    @Test
    fun openCodeFindsItsBoxWhereverTheScreenPutsIt() {
        assertEquals(
            "a wrap after a space",
            line("the quick brown fox"),
            opencode("the quick ", "brown fox"),
        )
        assertEquals(
            "after a slash",
            line("see https://example.com/ now"),
            opencode("see https:/", "/example.", "com/ now"),
        )
        assertEquals(
            "a long word cut to fill rows",
            line("abcdefghijklmnopqrstuvwxyz now"),
            opencode("abcdefghijk", "lmnopqrstuv", "wxyz now"),
        )
        assertEquals(
            "only what is before the cursor",
            line("the quick b"),
            opencode("the quick ", "brown fox", row = 2, column = 6),
        )
        assertEquals(
            "with rows below it",
            line("the "),
            opencode("the quick ", "brown fox", row = 1, column = 9),
        )
        assertEquals(
            "at the screen's top",
            line("the quick brown fox"),
            OpenCode.input(
                TextScreen(
                    listOf("  ┃  the quick ", "  ┃  brown fox", "  ┃", "  ╹" + "▀".repeat(15)),
                    20,
                    1,
                    14,
                    ::wide,
                ),
            ),
        )
        assertEquals(
            "under a row without its bar",
            line("hello"),
            OpenCode.input(
                TextScreen(
                    listOf("header", "  ┃  hello", "  ┃", "  ╹" + "▀".repeat(15)),
                    20,
                    1,
                    10,
                    ::wide,
                ),
            ),
        )
        assertEquals("an empty box", line(""), opencode("", column = 5))
        assertEquals(
            "an empty box, its placeholder after the cursor",
            line(""),
            opencode("Ask ", "anything… ", "\"Fix ", "broken ", "tests\"", row = 1, column = 5),
        )
        assertEquals(
            "a wide screen's sidebar beside the box's rows, its edge's included",
            line("abcdefghijklmn now"),
            OpenCode.input(
                TextScreen(
                    listOf(
                        "  ┃" + " ".repeat(14) + "sidebar",
                        "  ┃  abcdefghijk",
                        "  ┃  lmn now",
                        "  ┃",
                        "  ╹" + "▀".repeat(15) + "  sidebar",
                    ),
                    30,
                    2,
                    12,
                    ::wide,
                ),
            ),
        )
        assertEquals(
            "a line's leading spaces after a previous line stay distinct from wrapped spaces",
            line("    return x"),
            opencode("fix this:", "    return ", "x"),
        )
        assertEquals(
            "narrow box with 1-cell padding measured from the footer row",
            line("the quick brown fox"),
            opencode("the quick ", "brown fox", bar = 1, pad = 1, textWidth = 11),
        )
        assertEquals(
            "narrow box keeps logical-line leading spaces",
            line("    return x"),
            opencode("fix this:", "    return ", "x", bar = 1, pad = 1, textWidth = 11),
        )
        assertEquals(
            "centred, and wider, a row as wide as its edge",
            line("abcdefghijklmn now"),
            opencode("abcdefghijkl", "mn now", bar = 3, textWidth = 12),
        )
        assertEquals(
            "ideographs break intercharacter to fill rows",
            line("雪が降る日は静かな町を歩く 안녕반갑다"),
            opencode("雪が降る日", "は静かな町", "を歩く 안녕", "반갑다"),
        )
        assertEquals(
            "ideographs followed by ASCII words reconstruct the space between ASCII words",
            line("雪が降る日は静かな町を歩く hi world"),
            opencode("雪が降る日", "は静かな町", "を歩く hi ", "world", textWidth = 10),
        )
        assertEquals(
            "wrapped space after a full row is elided and reconstructed",
            line("a bcdef gh ij"),
            opencode("a bcdef", "gh ij", textWidth = 7),
        )
    }

    @Test
    fun openCodeWrapsAsOpenTuiDoes() {
        fun rows(line: String, width: Int, cells: IntArray = cellsOf(line)) =
            OpenCode.wrap(line, width, cells).map { line.substring(it) }
        assertEquals(
            "after a break that fits, the break included",
            listOf("foo(", "bar)"),
            rows("foo(bar)", 4),
        )
        assertEquals(
            "closing punctuation stays attached instead of breaking before it",
            listOf("a ", "foo), ", "bar"),
            rows("a foo), bar", 6),
        )
        assertEquals(
            "Unicode closing punctuation stays attached to preceding punctuation",
            listOf("a ", "foo.）", "bar"),
            rows("a foo.） bar", 6),
        )
        assertEquals(
            "Unicode final quote stays attached to preceding punctuation",
            listOf("a ", "foo.” ", "bar"),
            rows("a foo.” bar", 6),
        )
        assertEquals(
            "CJK punctuation stays attached to preceding punctuation",
            listOf("a ", "foo.。", "bar"),
            rows("a foo.。 bar", 6),
        )
        assertEquals(
            "Unicode hyphen still breaks before non-closing text",
            listOf("foo\u2010", "bar"),
            rows("foo\u2010bar", 4),
        )
        assertEquals(
            "spaces overflowing a row or following a wrap are dropped",
            listOf("aaa  ", "bbb"),
            rows("aaa    bbb", 5),
        )
        assertEquals(
            "trailing wrapped space at end of line adds no empty row",
            listOf("hello"),
            rows("hello ", 5),
        )
        assertEquals(
            "logical-line leading spaces are preserved even when wrapping",
            listOf("    return", "x"),
            rows("    return x", 10),
        )
        assertEquals(
            "a word that fills a row, then a space, drops the wrapped space",
            listOf("ab ", "cdefgh ", "ij"),
            rows("ab cdefgh ij", 8),
        )
        assertEquals(
            "words filling rows drop overflowing spaces cleanly",
            listOf("hello", "world", "foo ", "bar"),
            rows("hello world foo bar", 5),
        )
        assertEquals(
            "a word longer than a row moves to its own row and cuts by whole clusters",
            listOf("a ", "12345", "67890", "xy"),
            rows("a 1234567890xy", 5),
        )
        assertEquals(
            "ASCII/CJK script transition allows breaking between scripts",
            listOf("ab cd", "雪雪"),
            rows("ab cd雪雪", 6),
        )
        assertEquals(
            "CJK/ASCII script transition allows breaking after CJK",
            listOf("雪雪", "cd"),
            rows("雪雪cd", 4),
        )
        assertEquals(
            "CJK intercharacter breaks fill rows across Hangul and Han",
            listOf("오늘 날", "씨가"),
            rows("오늘 날씨가", 7),
        )
        assertEquals(
            "kana middle dot stays attached to preceding kana",
            listOf("アア", "ア・イ"),
            rows("アアア・イ", 6),
        )
        assertEquals(
            "supplementary-plane Han ideographs break intercharacter and at ASCII transitions",
            listOf("ab", "\uD840\uDC00", "\uD840\uDC01", "cd"),
            rows("ab\uD840\uDC00\uD840\uDC01cd", 3, intArrayOf(1, 1, 2, 0, 2, 0, 1, 1)),
        )
        assertEquals(
            "ASCII underscore joins word runs across script transition",
            listOf("a_b", "雪c"),
            rows("a_b雪c", 3),
        )
        assertEquals(
            "narrow width forces a single wide cluster without looping",
            listOf("雪", "雪"),
            rows("雪雪", 1),
        )
        assertEquals(
            "space with a combining mark is preserved whitespace and not dropped",
            listOf("abcde", " \u0301f"),
            rows("abcde \u0301f", 5, intArrayOf(1, 1, 1, 1, 1, 1, 0, 1)),
        )
        assertEquals(
            "punctuation with a combining mark stays a break point",
            listOf("foo-\u0301", "bar"),
            rows("foo-\u0301bar", 4, intArrayOf(1, 1, 1, 1, 0, 1, 1, 1)),
        )
        assertEquals(
            "non-closing Unicode character after punctuation still breaks",
            listOf("foo.", "—bar"),
            rows("foo.—bar", 5),
        )
        assertEquals(
            "soft hyphen after punctuation is not closing punctuation",
            listOf("foo.", "\u00ADbar"),
            rows("foo.\u00ADbar", 4),
        )
        assertEquals(
            "leading zero-width break cluster keeps following space on row 0",
            listOf("\u00AD ", "abcde"),
            rows("\u00AD abcde", 5, intArrayOf(0, 1, 1, 1, 1, 1, 1)),
        )
        assertEquals(
            "leading zero-width break cluster commits before overflowing wide space",
            listOf("\u00AD", "a"),
            rows("\u00AD\u3000a", 1, intArrayOf(0, 2, 1)),
        )
        assertEquals("a line break, and an empty line", listOf("ab", "", "c"), rows("ab\n\nc", 6))
        assertEquals(
            "a mark, sharing its letter's cell, stays with it",
            listOf("abcde\u0301", "fg"),
            rows("abcde\u0301fg", 5, intArrayOf(1, 1, 1, 1, 1, 0, 1, 1)),
        )
    }

    @Test
    fun screensWithNoReadableBoxAreGeneric() {
        assertEquals("no prompt row", Generic, box("  one", "  two"))
        assertEquals("the cursor left of the box", Generic, box("› hello", column = 1))
        assertEquals("a row that isn't the box's", Generic, box("› one", "x two", "  three"))
        assertEquals("a blank row", Generic, box("› one", "", "  three"))
        assertEquals("rows that no input draws", Generic, box("› abcdefghijklmnopq", "   x"))
        assertEquals(
            "rows that no input draws, with the box going on under them",
            Generic,
            box("› abcdefghijklmnopq", "   x", "  more", row = 1, column = 4),
        )
        assertEquals("the cursor off the screen", Generic, box("› one", row = 3))
        assertEquals(
            "a shell's input",
            Generic,
            Bash.input(TextScreen(listOf("$ echo hi"), 20, 0, 9)),
        )
        assertEquals(
            "OpenCode: no bar on the cursor's row",
            Generic,
            OpenCode.input(TextScreen(listOf("hello"), 20, 0, 5)),
        )
        assertEquals(
            "OpenCode: text before the bar",
            Generic,
            OpenCode.input(TextScreen(listOf("ab┃  hello", "  ╹▀▀▀"), 20, 0, 10)),
        )
        assertEquals(
            "OpenCode: the cursor off the screen",
            Generic,
            OpenCode.input(TextScreen(listOf("  ┃  hello"), 20, 3, 5)),
        )
        assertEquals(
            "OpenCode: no bottom edge",
            Generic,
            OpenCode.input(TextScreen(listOf("  ┃", "  ┃  hello"), 20, 1, 10)),
        )
        assertEquals(
            "OpenCode: an edge under a row without the bar",
            Generic,
            OpenCode.input(
                TextScreen(listOf("  ┃  hello", "x", "  ╹" + "▀".repeat(15)), 20, 0, 10),
            ),
        )
        assertEquals(
            "OpenCode: the cursor left of the text",
            Generic,
            opencode("hello", column = 3),
        )
        assertEquals(
            "OpenCode: the cursor left of narrow-box text",
            Generic,
            opencode("hello", bar = 1, pad = 1, column = 2),
        )
        assertEquals(
            "OpenCode: box edge too narrow for padding",
            Generic,
            OpenCode.input(TextScreen(listOf("  ┃  h", "  ╹▀▀▀"), 20, 0, 6)),
        )
        assertEquals(
            "Copilot CLI: a rail with no top",
            Generic,
            CopilotCli.input(TextScreen(listOf("┃ hello", "╹" + "▀".repeat(19)), 20, 0, 7)),
        )
        assertEquals(
            "Copilot CLI: a rail under a row that isn't its top",
            Generic,
            CopilotCli.input(
                TextScreen(listOf("header", "┃ hello", "╹" + "▀".repeat(19)), 20, 1, 7),
            ),
        )
        assertEquals(
            "Copilot CLI: a rail with no bottom",
            Generic,
            CopilotCli.input(
                TextScreen(listOf("╻" + "▄".repeat(19), "┃ hello", "footer"), 20, 1, 7),
            ),
        )
        assertEquals(
            "Copilot CLI: the cursor off the screen",
            Generic,
            CopilotCli.input(TextScreen(listOf("╻" + "▄".repeat(19), "┃ hello"), 20, 3, 7)),
        )
        assertEquals(
            "Copilot CLI: the cursor left of the rail's text",
            Generic,
            rail("hello", column = 1),
        )
    }

    @Test
    fun editorsReadTheLineUpToTheCursorAsTheyDrawIt() {
        // vim and Neovim in insert mode read the rows that the terminal wrapped, including a
        // prompt's marker, up to the
        // cursor.
        fun vi(cursorStyle: Int = 1, last: String = "-- INSERT --") =
            TextScreen(
                listOf("one", "> the quick ", "brown", "", last),
                12,
                cursorRow = 2,
                cursorColumn = 5,
                wrapped = setOf(1),
                cursorStyle = cursorStyle,
            )
        assertEquals(line("> the quick brown"), Vim.input(vi()))
        assertEquals(
            "Neovim's bar cursor",
            line("> the quick brown"),
            Neovim.input(vi(cursorStyle = 6, last = "")),
        )
        assertEquals(
            "a blinking bar",
            line("> the quick brown"),
            Neovim.input(vi(cursorStyle = 5, last = "")),
        )
        assertEquals(
            "vim's bar, which may be the one the shell left",
            Generic,
            Vim.input(vi(cursorStyle = 6, last = "")),
        )
        // Any other cursor that Neovim sets means a mode whose keys are commands or characters: its
        // steady block
        // (normal, visual, and command-line mode) and its underline (operator-pending mode, as
        // after `d`, and replace
        // mode). Otherwise the input is generic: vim's cursor, which may be the shell's, or the
        // terminal's own cursor
        // (Neovim's terminal mode).
        assertEquals("normal mode", ProgramInput.Keys, Neovim.input(vi(cursorStyle = 2, last = "")))
        assertEquals(
            "visual mode",
            ProgramInput.Keys,
            Neovim.input(vi(cursorStyle = 2, last = "-- VISUAL --")),
        )
        assertEquals(
            "operator-pending mode",
            ProgramInput.Keys,
            Neovim.input(vi(cursorStyle = 4, last = "")),
        )
        assertEquals(
            "replace mode",
            ProgramInput.Keys,
            Neovim.input(vi(cursorStyle = 4, last = "-- REPLACE --")),
        )
        assertEquals(
            "vim's block, which may be the shell's",
            Generic,
            Vim.input(vi(cursorStyle = 2, last = "-- VISUAL --")),
        )
        assertEquals(
            "insert mode's own line wins",
            line("> the quick brown"),
            Neovim.input(vi(cursorStyle = 2)),
        )
        assertEquals(
            "the terminal's own cursor",
            Generic,
            Neovim.input(vi(cursorStyle = 1, last = "")),
        )

        // emacs: rows end in its continuation glyph, which isn't part of the line, but a `\`
        // elsewhere is.
        val emacs =
            TextScreen(
                listOf("menu", "the quick\\", " brown fo\\", "x a\\b"),
                10,
                cursorRow = 3,
                cursorColumn = 5,
            )
        assertEquals(line("the quick brown fox a\\b"), Emacs.input(emacs))

        // nano: a line scrolled sideways, with its start out of view, shows `<` in reverse video. A
        // `<` that's part of
        // the line stays.
        fun nano(first: String, inverse: Boolean, column: Int = first.length) =
            Nano.input(
                TextScreen(
                    listOf("  GNU nano", first),
                    20,
                    cursorRow = 1,
                    cursorColumn = column,
                    inverse = if (inverse) setOf(1 to 0) else emptySet(),
                ),
            )
        assertEquals(line("by the warm fire"), nano("<by the warm fire", inverse = true))
        assertEquals(line("<div>"), nano("<div>", inverse = false))
        assertEquals("the cursor on the mark", Generic, nano("<by", inverse = true, column = 0))
    }

    @Test
    fun pagersAndTmuxModesTakePlainKeys() {
        val screen = TextScreen(listOf("the quick brown fox", "(END)"), 20, 1, 5)
        assertEquals(ProgramInput.Keys, Pagers.input(screen))
        assertEquals(ProgramInput.Keys, TmuxModes.input(screen))
    }

    @Test
    fun aBoxIsRecognizedOnlyWhenFramedAsItsProgramDrawsIt() {
        val rule = "─".repeat(20)
        fun screen(vararg rows: String, row: Int, column: Int) =
            TextScreen(rows.toList(), 20, row, column)
        val claude =
            screen("● Done.", rule, "❯\u00a0hello", rule, "  ⏸ manual mode on", row = 2, column = 7)
        assertTrue(ClaudeCode.recognises(claude))
        // The rows below the cursor's continue the box down to the rule below it, and the cursor
        // must be in its text.
        assertTrue(
            ClaudeCode.recognises(
                screen(rule, "❯\u00a0the quick", "  brown fox", rule, row = 1, column = 5),
            ),
        )
        assertFalse(
            "the cursor left of its text",
            ClaudeCode.recognises(screen(rule, "❯\u00a0hello", rule, row = 1, column = 1)),
        )
        assertFalse(
            "no rule over it",
            ClaudeCode.recognises(screen("hello", "❯\u00a0hello", rule, row = 1, column = 7)),
        )
        assertFalse(
            "no rule under it",
            ClaudeCode.recognises(screen(rule, "❯\u00a0hello", "", row = 1, column = 7)),
        )
        assertFalse(
            "the screen's last row",
            ClaudeCode.recognises(screen(rule, "❯\u00a0hello", row = 1, column = 7)),
        )
        assertFalse(
            "a rule with text in it",
            ClaudeCode.recognises(screen("──── a ────", "❯\u00a0hello", rule, row = 1, column = 7)),
        )
        // Prompts that only look like a program's: a shell's, starship's `❯ ` (which Copilot CLI's
        // plain box has,
        // framed), Python's, and a box that a file showed, with the cursor below it.
        for (lookalike in
            listOf(
                screen("$ hello", row = 0, column = 7),
                screen("> hello", row = 0, column = 7),
                screen("❯ hello", row = 0, column = 7),
                screen("❯\u00a0hello", row = 0, column = 7),
                screen(">>> hello", row = 0, column = 9),
                screen(rule, "❯\u00a0hello", rule, "$ ", row = 3, column = 2),
            )) {
            for (plugin in Programs.all) assertFalse(
                "${plugin.id}: ${lookalike.text(lookalike.cursorRow)}",
                plugin.recognises(lookalike),
            )
        }
        assertTrue(CopilotCli.recognises(screen(rule, "❯ hello", rule, row = 1, column = 7)))
        assertFalse(ClaudeCode.recognises(screen(rule, "❯ hello", rule, row = 1, column = 7)))
        assertFalse(Agy.recognises(screen(rule, "❯ hello", rule, row = 1, column = 7)))
        assertTrue(Agy.recognises(screen(rule, "> hello", rule, row = 1, column = 7)))
        assertFalse(ClaudeCode.recognises(screen(rule, "> hello", rule, row = 1, column = 7)))
        assertFalse(CopilotCli.recognises(screen(rule, "> hello", rule, row = 1, column = 7)))
        // Gemini CLI's prompts between half blocks: its own, and those of its shell mode and YOLO
        // mode.
        for (prompt in listOf(" > ", " ! ", " * ")) {
            assertTrue(
                prompt,
                GeminiCli.recognises(
                    screen("▄".repeat(20), "${prompt}hello", "▀".repeat(20), row = 1, column = 8),
                ),
            )
        }
        assertFalse(GeminiCli.recognises(screen("", " > hello", "", row = 1, column = 8)))
        // Copilot CLI's rail, whose edges continue in half blocks, and OpenCode's bar, which only
        // OpenCode draws with
        // nothing above it.
        val rail =
            screen("╻" + "▄".repeat(19), "┃ hello", "╹" + "▀".repeat(19), row = 1, column = 7)
        assertTrue(CopilotCli.recognises(rail))
        assertFalse(OpenCode.recognises(rail))
        assertFalse(
            "a rail's edges alone",
            CopilotCli.recognises(screen("╻", "┃ hello", "╹", row = 1, column = 7)),
        )
        val bar =
            screen("", "  ┃", "  ┃  hello", "  ┃", "  ╹" + "▀".repeat(17), row = 2, column = 10)
        assertTrue(OpenCode.recognises(bar))
        assertFalse(CopilotCli.recognises(bar))
        val narrowBar =
            screen(
                "",
                " ┃",
                " ┃ hello",
                " ┃",
                " ┃ Big Pickle",
                " ╹" + "▀".repeat(17),
                row = 2,
                column = 8,
            )
        assertTrue(OpenCode.recognises(narrowBar))
        assertFalse(
            "narrow box cursor left of text",
            OpenCode.recognises(
                screen(
                    "",
                    " ┃ hello",
                    " ┃ Big Pickle",
                    " ╹" + "▀".repeat(17),
                    row = 1,
                    column = 2,
                ),
            ),
        )
        assertFalse(
            "the cursor left of its text",
            OpenCode.recognises(
                screen("", "  ┃  hello", "  ╹" + "▀".repeat(17), row = 1, column = 3),
            ),
        )
        assertTrue(
            "its bar from the screen's top",
            OpenCode.recognises(screen("  ┃  hello", "  ╹" + "▀".repeat(17), row = 0, column = 10)),
        )
        assertFalse(
            "a bottom edge too short",
            OpenCode.recognises(screen("", "  ┃  hello", "  ╹▀▀▀", row = 1, column = 10)),
        )
        assertFalse(
            "narrow box bottom edge too short",
            OpenCode.recognises(
                screen("", " ┃ h", " ┃ B", " ╹▀▀▀", row = 1, column = 3),
            ),
        )
        assertTrue(
            "footer with unexpected indent falls back to 2-cell padding",
            OpenCode.recognises(
                screen(
                    "",
                    "  ┃  hello",
                    "  ┃   footer",
                    "  ╹" + "▀".repeat(17),
                    row = 1,
                    column = 10,
                ),
            ),
        )
        val top = "╻" + "▄".repeat(19)
        val bottom = "╹" + "▀".repeat(19)
        assertFalse(
            "the cursor on the rail",
            CopilotCli.recognises(screen(top, "┃ hello", bottom, row = 1, column = 0)),
        )
        assertFalse(
            "a top edge too short",
            CopilotCli.recognises(screen("╻▄▄", "┃ hello", bottom, row = 1, column = 7)),
        )
        assertFalse(
            "a bottom edge too short",
            CopilotCli.recognises(screen(top, "┃ hello", "╹▀▀", row = 1, column = 7)),
        )
    }

    @Test
    fun codexComposerIsRecognizedUnderItsHeaderAndResembledAlone() {
        fun screen(vararg rows: String, row: Int, column: Int) =
            TextScreen(rows.toList(), 30, row, column)
        val header = ">_ OpenAI Codex (v0.167.1)"
        assertTrue(
            Codex.recognises(
                screen(header, "", "› hello", "", "  gpt-5 high", row = 2, column = 7),
            ),
        )
        assertTrue(Codex.resembles(screen("› hello", "", row = 0, column = 7)))
        assertTrue(
            "its composer on the screen's last row",
            Codex.resembles(screen("› hello", row = 0, column = 7)),
        )
        assertFalse("no header", Codex.recognises(screen("› hello", "", row = 0, column = 7)))
        assertFalse(
            "the cursor left of its text",
            Codex.resembles(screen(header, "› hello", "", row = 1, column = 0)),
        )
        assertFalse("a row under it", Codex.resembles(screen("› hello", "$ ", row = 0, column = 7)))
    }

    @Test
    fun vimAndNeovimTerminalModeIsGeneric() {
        val terminal =
            TextScreen(
                listOf("$ ls", "-- TERMINAL --"),
                20,
                cursorRow = 0,
                cursorColumn = 4,
                cursorStyle = 2,
            )
        assertEquals(Generic, Neovim.input(terminal))
        assertEquals(Generic, Vim.input(terminal))
    }

    @Test
    fun editorsCopyTheirLinesWithoutTheirMarks() {
        fun copy(
            plugin: ProgramPlugin,
            rows: List<String>,
            selected: List<IntRange>,
            inverse: Set<Pair<Int, Int>> = emptySet(),
            wrapped: Set<Int> = emptySet(),
        ) =
            plugin.copy(
                TextSelection(
                    TextScreen(
                        rows.take(selected.size),
                        10,
                        0,
                        0,
                        wrapped = wrapped,
                        inverse = inverse,
                    ),
                    selected,
                ),
            )
        val whole = 0..9
        // emacs: a line on several rows joins unchanged where the selection continues with it.
        // Otherwise each row is a
        // line, trimmed.
        val emacs = listOf("the quick\\", " brown fo\\", "x", "next  ")
        assertEquals(
            "the quick brown fox\nnext",
            copy(Emacs, emacs, listOf(whole, whole, whole, whole)),
        )
        assertEquals("from partway, to partway", "quick br", copy(Emacs, emacs, listOf(4..9, 0..2)))
        assertEquals(
            "its line going on past the selection",
            "the quick brown fo",
            copy(Emacs, emacs, listOf(whole, whole)),
        )
        // nano: its marks, in reverse video, aren't part of the line, but the line's own `<` and
        // `>` are.
        val nano = listOf("<e quick b>", "<div> a  >")
        assertEquals(
            "e quick b\n<div> a  >",
            copy(Nano, nano, listOf(whole, whole), inverse = setOf(0 to 0, 0 to 9)),
        )
        assertEquals("a mark alone", "", copy(Nano, nano, listOf(0..0), inverse = setOf(0 to 0)))
        // vim: the rows that the terminal wrapped join with each row's trailing spaces kept, as in
        // any editor.
        assertEquals(
            "the quick brown",
            copy(Vim, listOf("the quick ", "brown"), listOf(whole, whole), wrapped = setOf(0)),
        )
        assertEquals(
            "the quick brown",
            copy(Nano, listOf("the quick ", "brown"), listOf(whole, whole), wrapped = setOf(0)),
        )
        assertNull(
            "a program without a copy of its own",
            Bash.copy(TextSelection(TextScreen(listOf("x"), 10, 0, 0), listOf(whole))),
        )
    }

    @Test
    fun boxReaderMemoizationIsSafeAcrossConcurrentThreads() {
        val cases =
            listOf(
                {
                    Codex.input(
                        TextScreen(listOf("› the quick brown", "  fox jumps"), 20, 1, 11, ::wide),
                    )
                } to line("the quick brown fox jumps"),
                {
                    Codex.input(
                        TextScreen(listOf("› abcdefghijklmnopq", "  rstu now"), 20, 1, 10, ::wide),
                    )
                } to line("abcdefghijklmnopqrstu now"),
                {
                    ClaudeCode.input(
                        TextScreen(
                            listOf("❯\u00a0see https://exam", "  ple.com/x now"),
                            20,
                            1,
                            15,
                            ::wide,
                        ),
                    )
                } to line("see https://example.com/x now"),
                {
                    ClaudeCode.input(
                        TextScreen(
                            listOf("❯\u00a0the quick fox is", "  here"),
                            20,
                            1,
                            6,
                            ::wide,
                        ),
                    )
                } to line("the quick fox is here"),
            )
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures =
                List(4) { worker ->
                    pool.submit {
                        repeat(200) { iteration ->
                            val (read, expected) = cases[(worker + iteration) % cases.size]
                            assertEquals(expected, read())
                        }
                    }
                }
            for (future in futures) {
                future.get(30, TimeUnit.SECONDS)
            }
        } finally {
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS))
        }
    }
}
