package com.tntmux.programs

import com.tntmux.terminal.api.ProgramInput
import com.tntmux.terminal.api.TerminalScreenView

/**
 * OpenCode. It runs as `opencode`, or as `opencode2` (`@opencode/cli`). npm installs its native
 * binary as `opencode.exe`, which is its name on macOS. Its title (OSC 0) is `OpenCode`, or `OC | `
 * followed by the session's title. It clears its title as it ends. The plugin is written against
 * OpenCode 2.6.4 (OpenTUI 0.9.18), the version its recordings show.
 */
object OpenCode : ProgramPlugin {
    override val requiresInputRecording = true
    override val inputInBox = true
    override val id = "opencode"
    override val label = "OpenCode"
    override val commands = setOf("opencode", "opencode2")
    override val titles = Regex("""^(OpenCode\s*$|OC \| \S)""")

    /**
     * Returns whether the screen shows OpenCode's box as only OpenCode draws it: found by [box]
     * with the cursor in its text, with nothing above the top of its bar (Copilot CLI's rail has
     * `╻` there), and with its bottom edge continuing in half blocks.
     */
    override fun recognises(screen: TerminalScreenView): Boolean {
        val found = box(screen) ?: return false
        val bar = found.bar
        var top = screen.cursorRow
        while (top > 0 && screen.text(top - 1, bar, bar + 1) == "┃") top--
        return screen.cursorColumn >= found.place.columns.first &&
            (top == 0 || screen.text(top - 1, bar, bar + 1).isBlank()) &&
            screen.text(found.bottom, bar, bar + 5) == "╹" + "▀".repeat(4)
    }

    private val reader = BoxReader(WholeWords(::wrap))

    override fun input(screen: TerminalScreenView) =
        place(screen)?.let { reader.read(screen, it) } ?: ProgramInput.Generic

    private class OpenCodeBox(val bar: Int, val bottom: Int, val place: BoxPlace)

    /**
     * Returns where the prompt box is (`packages/tui/src/component/prompt/index.tsx`). A bar, `┃`,
     * runs down the box's left side on every row from the cursor's down to the bottom row, which is
     * `╹` followed by `▀`s whose length shows the box's right edge. OpenCode 2.6.4 pads both sides
     * by 1 cell on narrow screens (`width < 44`) and 2 cells otherwise; the footer row directly
     * above `╹` carries the same left padding, so the plugin measures the padding from that row
     * when present and falls back to 2 cells. The box moves with the screen (centered on the home
     * screen, and beside the sidebar on a wide one), so the plugin finds it from the cursor's row,
     * where the bar is the first character.
     */
    fun place(screen: TerminalScreenView): BoxPlace? = box(screen)?.place

    private fun box(screen: TerminalScreenView): OpenCodeBox? {
        val row = screen.cursorRow
        if (row >= screen.rows) return null
        val line = screen.text(row)
        val bar =
            line.indexOf('┃').takeIf { it >= 0 && line.substring(0, it).isBlank() } ?: return null
        fun mark(at: Int) = screen.text(at, bar, bar + 1)
        val end =
            (row + 1 until screen.rows).firstOrNull { mark(it) != "┃" }?.takeIf { mark(it) == "╹" }
                ?: return null
        val railEnd =
            bar + 1 + screen.text(end, bar + 1, screen.columns).takeWhile { it == '▀' }.length
        val pad = padding(screen, bar, row, end, railEnd)
        val left = bar + 1 + pad
        val edge = railEnd - pad
        if (edge <= left) return null
        fun hasText(at: Int) = mark(at) == "┃" && screen.text(at, left, edge).isNotBlank()
        var top = row
        while (top > 0 && hasText(top - 1)) top--
        var bottom = row
        while (hasText(bottom + 1)) bottom++
        return OpenCodeBox(bar, end, BoxPlace(top..bottom, left until edge))
    }

    private fun padding(
        screen: TerminalScreenView,
        bar: Int,
        cursorRow: Int,
        end: Int,
        railEnd: Int,
    ): Int {
        if (end - 1 > cursorRow) {
            val indent = screen.text(end - 1, bar + 1, railEnd).indexOfFirst { !it.isWhitespace() }
            if (indent == 1 || indent == 2) return indent
        }
        return 2
    }

    /**
     * Wraps input as OpenCode 2.6.4 does: OpenTUI 0.9.18's word wrap
     * (`packages/native/src/utf8.zig` and `packages/native/src/text-buffer-view.zig`). Each logical
     * line breaks at whitespace (spaces, tabs, and Unicode spaces), at punctuation (`-/\.,;:!?`,
     * brackets, soft hyphen, hyphen, and CJK punctuation) unless followed by closing punctuation,
     * at ASCII/CJK script transitions, and between adjacent CJK characters (except before kana
     * combining/punctuation marks). A word wider than a row starts on its own row and is cut by
     * whole clusters. Leading indentation on a logical line is preserved; whitespace separators
     * that overflow a row or follow a soft wrap are dropped (`consumeDroppedWhitespace`).
     */
    fun wrap(line: String, width: Int, cells: IntArray): List<IntRange> {
        val rows = mutableListOf<IntRange>()
        var start = 0
        for (text in line.split('\n')) {
            rows += wrapLine(line, start, start + text.length, width, cells)
            start += text.length + 1
        }
        return rows
    }

    private enum class WordClass {
        ASCII_WORD,
        CJK_WORD,
        OTHER,
    }

    private enum class BreakKind {
        NONE,
        WHITESPACE,
        PRESERVED_WHITESPACE,
        PUNCTUATION,
        SCRIPT_TRANSITION,
        CJK_INTERCHARACTER,
    }

    private class Cluster(
        val start: Int,
        val end: Int,
        val width: Int,
        val cp: Int,
        val wordClass: WordClass,
        val baseBreak: BreakKind,
    )

    private const val WHITESPACE_BREAKS =
        " \t\u00A0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200A" +
            "\u202F\u205F\u3000\u200B"

    private const val PUNCTUATION_BREAKS =
        "-/\\.,;:!?()[]{}\u00AD\u2010\u3001\u3002\uFF01\uFF0C\uFF1A\uFF1F"

    private const val ASCII_CLOSING_PUNCTUATION = ".,;:!?)]}"

    private const val KANA_NO_BREAK = "\u3099\u309A\u30A0\u30FB"

    private val CJK_WORD_RANGES =
        arrayOf(
            0x3400..0x4DBF,
            0x4E00..0x9FFF,
            0xF900..0xFAFF,
            0x20000..0x2A6DF,
            0x2A700..0x2B73F,
            0x2B740..0x2B81F,
            0x2B820..0x2CEAF,
            0x2CEB0..0x2EBEF,
            0x2EBF0..0x2EE5D,
            0x2F800..0x2FA1F,
            0x3040..0x309F,
            0x30A0..0x30FF,
            0x31F0..0x31FF,
            0xFF66..0xFF9D,
            0x1100..0x11FF,
            0x3130..0x318F,
            0xA960..0xA97F,
            0xAC00..0xD7AF,
            0xD7B0..0xD7FF,
        )

    private fun baseBreakKind(cp: Int): BreakKind {
        if (cp <= 0xFFFF) {
            val ch = cp.toChar()
            if (ch in WHITESPACE_BREAKS) return BreakKind.WHITESPACE
            if (ch in PUNCTUATION_BREAKS) return BreakKind.PUNCTUATION
        }
        return BreakKind.NONE
    }

    private fun isLineClosingPunctuation(cp: Int): Boolean {
        if (cp <= 0x7F) return cp.toChar() in ASCII_CLOSING_PUNCTUATION
        val type = Character.getType(cp)
        return type == Character.END_PUNCTUATION.toInt() ||
            type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
            (cp != 0x00AD && cp != 0x2010 && baseBreakKind(cp) == BreakKind.PUNCTUATION)
    }

    private fun classifyWordClass(cp: Int): WordClass {
        if (cp <= 0x7F) {
            val ch = cp.toChar()
            return if (ch.isLetterOrDigit() || ch == '_') WordClass.ASCII_WORD else WordClass.OTHER
        }
        return if (CJK_WORD_RANGES.any { cp in it }) WordClass.CJK_WORD else WordClass.OTHER
    }

    private fun isCjkIntercharacterBreak(
        prevClass: WordClass,
        currClass: WordClass,
        currCp: Int,
    ): Boolean =
        prevClass == WordClass.CJK_WORD &&
            currClass == WordClass.CJK_WORD &&
            (currCp > 0xFFFF || currCp.toChar() !in KANA_NO_BREAK)

    private fun isCjkAsciiTransition(prevClass: WordClass, currClass: WordClass): Boolean =
        (prevClass == WordClass.CJK_WORD && currClass == WordClass.ASCII_WORD) ||
            (prevClass == WordClass.ASCII_WORD && currClass == WordClass.CJK_WORD)

    private fun clusterBreakKind(line: String, start: Int, end: Int): BreakKind {
        var pos = start
        val firstCp = line.codePointAt(pos)
        var kind = baseBreakKind(firstCp)
        pos += Character.charCount(firstCp)
        while (pos < end) {
            val cp = line.codePointAt(pos)
            val next = baseBreakKind(cp)
            kind =
                if (kind == BreakKind.WHITESPACE || next == BreakKind.WHITESPACE) {
                    BreakKind.PRESERVED_WHITESPACE
                } else if (kind == BreakKind.NONE) {
                    next
                } else {
                    kind
                }
            pos += Character.charCount(cp)
        }
        return kind
    }

    private fun clustersOf(line: String, from: Int, to: Int, cells: IntArray): List<Cluster> {
        val result = mutableListOf<Cluster>()
        var i = from
        while (i < to) {
            val start = i
            val colWidth = cells[i]
            i++
            while (i < to && cells[i] == 0) i++
            val cp = line.codePointAt(start)
            result +=
                Cluster(
                    start = start,
                    end = i,
                    width = colWidth,
                    cp = cp,
                    wordClass = classifyWordClass(cp),
                    baseBreak = clusterBreakKind(line, start, i),
                )
        }
        return result
    }

    private fun wrapLine(
        line: String,
        from: Int,
        to: Int,
        width: Int,
        cells: IntArray,
    ): List<IntRange> {
        if (from == to) return listOf(from until from)
        val clusters = clustersOf(line, from, to, cells)
        val rows = mutableListOf<IntRange>()
        var rowStart = -1
        var rowEnd = from
        var used = 0
        var hasNonWhitespace = false

        fun appendClusters(cFrom: Int, cTo: Int, cols: Int) {
            if (rowStart < 0) rowStart = clusters[cFrom].start
            rowEnd = clusters[cTo - 1].end
            used += cols
        }

        fun commitRow() {
            rows += (rowStart until rowEnd)
            rowStart = -1
            used = 0
        }

        fun placePiece(cFrom: Int, cTo: Int, pieceCols: Int) {
            if (pieceCols <= width) {
                if (used > 0 && used + pieceCols > width) commitRow()
                appendClusters(cFrom, cTo, pieceCols)
                return
            }
            if (used > 0) commitRow()
            var pos = cFrom
            while (pos < cTo) {
                var taken = 0
                var next = pos
                while (next < cTo) {
                    val w = clusters[next].width
                    if (next > pos && taken + w > width) break
                    taken += w
                    next++
                    if (taken >= width) break
                }
                appendClusters(pos, next, taken)
                pos = next
                if (pos < cTo) commitRow()
            }
        }

        var segStart = 0
        var segWidth = 0
        for (i in clusters.indices) {
            val curr = clusters[i]
            val next = clusters.getOrNull(i + 1)
            var kind = curr.baseBreak
            if (kind == BreakKind.NONE && next != null) {
                kind =
                    when {
                        isCjkAsciiTransition(curr.wordClass, next.wordClass) ->
                            BreakKind.SCRIPT_TRANSITION
                        isCjkIntercharacterBreak(curr.wordClass, next.wordClass, next.cp) ->
                            BreakKind.CJK_INTERCHARACTER
                        else -> BreakKind.NONE
                    }
            }
            if (
                kind == BreakKind.PUNCTUATION && next != null && isLineClosingPunctuation(next.cp)
            ) {
                kind = BreakKind.NONE
            }

            when (kind) {
                BreakKind.WHITESPACE -> {
                    val wsWidth = curr.width
                    if (segStart < i && wsWidth > 0 && used + segWidth + wsWidth <= width) {
                        appendClusters(segStart, i + 1, segWidth + wsWidth)
                        hasNonWhitespace = true
                    } else {
                        if (segStart < i) {
                            placePiece(segStart, i, segWidth)
                            hasNonWhitespace = true
                        }
                        val preserveLeading = !hasNonWhitespace
                        if (!preserveLeading && used + wsWidth > width) {
                            if (rowStart >= 0) commitRow()
                        } else if (!preserveLeading && rowStart < 0) {
                            // Drop wrapped continuation separator (consumeDroppedWhitespace).
                        } else {
                            placePiece(i, i + 1, wsWidth)
                        }
                    }
                    segStart = i + 1
                    segWidth = 0
                }
                BreakKind.PUNCTUATION,
                BreakKind.PRESERVED_WHITESPACE,
                BreakKind.SCRIPT_TRANSITION,
                BreakKind.CJK_INTERCHARACTER -> {
                    placePiece(segStart, i + 1, segWidth + curr.width)
                    hasNonWhitespace = true
                    segStart = i + 1
                    segWidth = 0
                }
                BreakKind.NONE -> segWidth += curr.width
            }
        }
        if (segStart < clusters.size) {
            placePiece(segStart, clusters.size, segWidth)
        }
        if (rowStart >= 0) commitRow()
        return rows
    }
}
