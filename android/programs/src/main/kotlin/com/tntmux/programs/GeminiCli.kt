package com.tntmux.programs

import com.tntmux.terminal.api.TerminalScreenView

/**
 * Gemini CLI. npm's and Homebrew's builds run it as `node`, and its release binary as `gemini`. Its
 * `packages/cli/src/utils/windowTitle.ts` (0.67.0) pads every title to 80 columns. In a folder
 * named `work`, the title is `Gemini CLI (work)` with status titles off. Otherwise it's a status
 * glyph, two spaces, and the status, such as `◇ Ready (work)`, `⏲ Working… (work)`, `✋ Action
 * Required (work)`, or `✦ ` and what it's thinking. Versions before 0.25 set `Gemini - work`. It
 * clears its title as it ends, and sets none with `ui.hideWindowTitle`. Half blocks frame its box.
 * The bundled recordings use Gemini CLI 0.67.0. In 0.71.1 the box appears before the authentication
 * banner. Text sent with Enter during that interval can stay in the box until the user submits it.
 */
object GeminiCli : ProgramPlugin {
    override val requiresInputRecording = true
    override val inputInBox = true
    override val id = "gemini"
    override val label = "Gemini CLI"
    override val commands = setOf("gemini")
    override val titles = Regex("""^(Gemini CLI \(|Gemini - \S|[◇⏲✋✦] {2}\S)""")

    // Its prompts: its own, and those of its shell mode and YOLO mode. The plugin reads no input in
    // the last two
    // ("Limits" in docs/program-reference.md), but they still identify its box.
    private val boxes by lazy {
        listOf(box) + listOf(" ! ", " * ").map { InputBox(it, indent = 3, margin = 3, ::wrap) }
    }

    override fun recognises(screen: TerminalScreenView) = boxes.any { it.framed(screen, '▄', '▀') }

    /**
     * Gemini CLI takes a CR within 30 ms of a typed character as Shift+Enter, which inserts a
     * newline, unless the kitty keyboard protocol is on (`FAST_RETURN_TIMEOUT` in
     * `KeypressContext.tsx`). tmux doesn't speak that protocol. A 50 ms gap on the server keeps the
     * CR outside that window.
     */
    override val enterGapMillis = 50

    /**
     * The prompt box. ` > ` starts it, and the rows below are indented 3 cells. The text ends 3
     * cells short of the right edge (`calculatePromptWidths` in `InputPrompt.tsx`, which takes 6
     * from the columns, and its `paddingX`), and is wrapped as [wrap] does.
     */
    val box = InputBox(" > ", indent = 3, margin = 3, ::wrap)

    override fun input(screen: TerminalScreenView) = box.read(screen)

    /**
     * Wraps input as the layout in Gemini CLI's `text-buffer.ts` does: first fit, with each line
     * between line breaks on rows of its own. A row ends before its last space, if that space fits
     * too, and one space after each row is dropped. A word too long for a row is cut where the row
     * is full.
     */
    fun wrap(line: String, width: Int, cells: IntArray): List<IntRange> {
        val rows = mutableListOf<IntRange>()
        var start = 0
        for (text in line.split('\n')) {
            val end = start + text.length
            var at = start
            if (at == end) rows += at until at
            while (at < end) {
                var used = 0
                var taken = 0
                var beforeSpace = 0
                for (c in at until end) {
                    if (used + cells[c] > width) {
                        if (beforeSpace > 0) taken = beforeSpace
                        break
                    }
                    used += cells[c]
                    taken++
                    if (line[c] == ' ') beforeSpace = taken - 1
                }
                rows += at until at + maxOf(taken, 1)
                at += maxOf(taken, 1)
                if (at < end && line[at] == ' ') at++
            }
            start = end + 1
        }
        return rows
    }
}
