package com.tntmux.programs

import com.tntmux.terminal.api.TerminalScreenView

/**
 * Codex. Its native binary runs as `codex`, including through npm's wrapper where Node can `execve`
 * it (Node 22.15 or later). With an older Node, or Codex 0.165 or earlier, npm's build runs it
 * under `node`. Older Homebrew casks install it as `codex-<target>`, which macOS cuts to 15
 * characters. Its titles name no program (its project, a spinner while it works, or `[ ! ] Action
 * Required`), so the plugin declares none. It clears its title as it ends. Its composer has no
 * frame, so the composer counts as its own box only with Codex's header, `>_ OpenAI Codex (v…)`, on
 * the screen above it. The plugin is written against Codex 0.177.3, the version its recordings
 * show.
 */
object Codex : ProgramPlugin {
    override val requiresInputRecording = true
    override val inputInBox = true
    override val id = "codex"
    override val label = "Codex"
    override val commands = setOf("codex")

    // The binary from Homebrew's cask, named for its target (`codex-aarch64-apple-darwin`), which
    // macOS cuts to 15
    // characters.
    private val cask = Regex("""codex-(?:aarch64|x86_64)[A-Za-z0-9._+-]*""")

    override fun claims(name: String) = name in commands || cask.matches(name)

    override fun recognises(screen: TerminalScreenView) =
        resembles(screen) && (0 until screen.cursorRow).any { ">_ OpenAI Codex" in screen.text(it) }

    /**
     * Returns whether the screen shows Codex's composer with the cursor in its text and nothing
     * below it: the row after it is blank, or there's none.
     */
    override fun resembles(screen: TerminalScreenView): Boolean {
        box.place(screen) ?: return false
        val end = box.end(screen)
        return screen.cursorColumn >= box.indent &&
            (end >= screen.rows || screen.text(end).isBlank())
    }

    /**
     * Codex treats a character arriving within its paste-burst window (`paste_burst.rs`) as part of
     * a paste, and suppresses CR submission within `PASTE_ENTER_SUPPRESS_WINDOW` (120 ms from Codex
     * 0.174.0). A 200 ms gap kept on the server clears that window with margin and submitted the
     * prompt in every test on Codex 0.177.3.
     */
    override val enterGapMillis = 200

    /**
     * The composer. `› ` starts it, and the rows below are indented 2 cells. The text ends 1 cell
     * short of the right edge (`LIVE_PREFIX_COLS` in `chat_composer.rs`, and the inset in
     * `composer_layout.rs`), and is wrapped as [wrap] does.
     */
    val box = InputBox("› ", indent = 2, margin = 1, ::wrap)

    override fun input(screen: TerminalScreenView) = box.read(screen)

    /**
     * Wraps input as Codex does (`bottom_pane/textarea/wrapping.rs`, with textwrap). A line break
     * ends a row. Otherwise a row ends at its last break that fits: a run of spaces, which hangs
     * past the row, or a break without a space ([breaks]). Spaces after a line's last word show. A
     * word too long for a row is broken to fill rows, and a line that fills its last row gets an
     * empty row after it, for the cursor.
     */
    fun wrap(line: String, width: Int, cells: IntArray): List<IntRange> {
        val rows = mutableListOf<IntRange>()
        var start = 0
        var lineEnd = -1
        while (true) {
            if (start > lineEnd)
                lineEnd = line.indexOf('\n', start).let { if (it < 0) line.length else it }
            // The longest part of the line from [start] that fits a row, and its cells.
            var fits = start
            var used = 0
            while (fits < lineEnd && used + cells[fits] <= width) used += cells[fits++]
            if (fits == lineEnd) {
                rows += start until lineEnd
                if (used == width) rows += lineEnd until lineEnd
                if (lineEnd == line.length) break
                start = lineEnd + 1
            } else if ((fits until lineEnd).all { line[it] == ' ' }) {
                rows += start until fits
                start = fits
            } else {
                // A row's text may be empty only where its line starts with spaces.
                val end =
                    (fits downTo start).firstOrNull { at ->
                        line[at] == ' ' && (at == start || line[at - 1] != ' ') ||
                            at > start && line[at - 1] != ' ' && breaks(line, at)
                    } ?: maxOf(fits, start + 1)
                rows += start until end
                start = (end until lineEnd).firstOrNull { line[it] != ' ' } ?: lineEnd
            }
        }
        return rows
    }

    /**
     * Returns whether textwrap breaks Codex's input before `text[at]`, where 0 < at <
     * `text.length`, with no space there. It breaks after a hyphen between letters or digits
     * (textwrap's hyphen splitter). Of Unicode's line breaks (Unicode Standard Annex 14), it breaks
     * after a slash before anything but a digit; after a dash, an ellipsis, or an ideographic
     * space; before an em dash; and beside the ideographs, kana, Hangul, and emoji that a line may
     * break around. It never breaks before a character that no line starts with, after one that no
     * line ends with, or between two em dashes. Unicode also breaks after `?`, `!`, `}`, or `|`
     * before a letter, but a space follows those far more often, so this model leaves them out, and
     * a wrap there reads as a space. For example, a URL's query wrapped after its `?` reads with a
     * space.
     */
    private fun breaks(text: String, at: Int): Boolean {
        if (
            text[at] in NO_BREAK_BEFORE ||
                text[at - 1] in NO_BREAK_AFTER ||
                text.startsWith("——", at - 1)
        )
            return false
        val before = text.codePointBefore(at)
        val after = text.codePointAt(at)
        return before == '-'.code &&
            at >= 2 &&
            Character.isLetterOrDigit(text.codePointBefore(at - 1)) &&
            Character.isLetterOrDigit(after) ||
            before == '/'.code && !Character.isDigit(after) ||
            text[at] == '—' ||
            text[at - 1] in "—–…\u3000" ||
            anywhere(before) ||
            anywhere(after)
    }

    // Returns whether a line may break before or after [codePoint]: a CJK character, a Hangul
    // character, or an emoji.
    // None of these comes before U+1100, the first Hangul block.
    private fun anywhere(codePoint: Int): Boolean =
        codePoint >= 0x1100 &&
            (Character.UnicodeScript.of(codePoint) in scripts || codePoint in 0x1F300..0x1FAFF)

    // The characters that no line starts with (Unicode's classes CL, CP, EX, IS, NS, CJ, IN, QU,
    // and SY, and BA's
    // ideographic space): closing brackets, `!?.,:;`, small kana, the long-vowel and iteration
    // marks, ellipses, quotes,
    // and `/`, including their CJK forms. Then the characters that no line ends with (OP and QU):
    // opening brackets and
    // quotes. The Japanese recordings at 40 columns show small kana.
    private const val NO_BREAK_BEFORE =
        "\u3000)]}!?.,:;/…‥\"'”’»、。，．：；！？・〜ー々ゝゞヽヾぁぃぅぇぉっゃゅょゎゕゖァィゥェォッャュョヮヵヶ」』）】〕〉》"
    private const val NO_BREAK_AFTER = "([{\"'“‘«「『（【〔〈《"

    private val scripts =
        setOf(
            Character.UnicodeScript.HAN,
            Character.UnicodeScript.HIRAGANA,
            Character.UnicodeScript.KATAKANA,
            Character.UnicodeScript.HANGUL,
        )
}
