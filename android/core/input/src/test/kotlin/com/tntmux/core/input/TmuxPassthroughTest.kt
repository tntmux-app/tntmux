package com.tntmux.core.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * tmux's passthrough in a pane's output (docs/program-plugins.md, "Where it plugs in"): an OSC 52
 * copy goes on unwrapped, and anything else is dropped.
 */
class TmuxPassthroughTest {
    private val copy = "\u001b]52;c;aGk=\u0007"

    // [sequence] as a program in tmux sends it: in tmux's envelope, each ESC doubled (Codex's
    // form).
    private fun wrapped(sequence: String) =
        "\u001bPtmux;" + sequence.replace("\u001b", "\u001b\u001b") + "\u001b\\"

    private fun filter(vararg writes: String): String {
        val passthrough = TmuxPassthrough()
        return writes.joinToString("") {
            passthrough.filter(it.toByteArray(Charsets.ISO_8859_1)).toString(Charsets.ISO_8859_1)
        }
    }

    @Test
    fun outputWithNothingToUnwrapIsTheSameArray() {
        val passthrough = TmuxPassthrough()
        // Text, and a program's sequences when no ESC is a P's or the write's last.
        for (output in
            listOf(
                "plain text, no escapes",
                "\u001b[1mbold\u001b[0m \u001b]0;title\u0007 \u001b[?1000h",
            )) {
            val bytes = output.toByteArray()
            assertSame(output, bytes, passthrough.filter(bytes))
        }
        // Other sequences, other control strings and near misses of the envelope go on as they
        // came.
        val others =
            "\u001b[1mbold\u001b[0m \u001b]0;title\u0007 \u001bP\$qm\u001b\\ \u001bPtmx \u001bPtmu\u001b[A \u001b\u001b[B end"
        assertEquals(others, filter(others))
    }

    @Test
    fun anOsc52CopyIsUnwrappedAndWhatSurroundsItKept() {
        assertEquals("A${copy}B", filter("A${wrapped(copy)}B"))
        // Ended by ST as well as BEL, it goes on ended by BEL; only its printable ASCII goes on, so
        // a line break, DEL or
        // high byte in its base64 reaches no emulator.
        assertEquals(copy, filter(wrapped("\u001b]52;c;aGk=\u001b\\")))
        assertEquals(copy, filter(wrapped("\u001b]52;c;aG\r\n\u007fék=\u0007")))
        // Split anywhere across writes, as tmux's %output lines split it; a write's last ESC is
        // held for the next.
        val whole = "A${wrapped(copy)}B${wrapped(copy)}C"
        for (split in 1 until whole.length) {
            assertEquals(
                "split at $split",
                "A${copy}B${copy}C",
                filter(whole.take(split), whole.drop(split)),
            )
        }
        assertEquals("abc\u001b[Adef", filter("abc\u001b", "[Adef"))
    }

    @Test
    fun anythingElseInAnEnvelopeIsDropped() {
        for (sequence in
            listOf(
                "\u001b[2J",
                "\u001b]0;title\u0007",
                "$copy$copy",
                "\u001b]52;c;aGk=",
                "52;c;aGk=\u0007",
                "",
            )) {
            assertEquals(sequence, "AB", filter("A${wrapped(sequence)}B"))
        }
        // An ESC before anything but a backslash stands for that byte, as tmux reads it: an OSC 52
        // whose ESC wasn't
        // doubled loses it, and is no copy; an escaped letter is the letter.
        assertEquals("AB", filter("A\u001bPtmux;\u001b]52;c;aGk=\u0007\u001b\\B"))
        assertEquals(
            "A${copy}B",
            filter("A\u001bPtmux;\u001b\u001b]52;c;aG\u001bk=\u0007\u001b\\B"),
        )
        // CAN and SUB are the envelope's too, as in tmux.
        assertEquals("AB", filter("A\u001bPtmux;abc\u0018VISIBLE\u001a\u001b\\B"))
    }

    @Test
    fun aStalledEnvelopeIsGivenUpAfterThirtySecondsAndOneTooLongIsDroppedWhole() {
        // Never ended (a viewer stopped mid-image, say): tmux reads what comes 5 s after it began
        // afresh, by its clock; the
        // app, a link's delays behind it, does so 30 s after.
        var nanos = 0L
        val passthrough = TmuxPassthrough { nanos }
        fun write(output: String) =
            passthrough
                .filter(output.toByteArray(Charsets.ISO_8859_1))
                .toString(Charsets.ISO_8859_1)
        assertEquals("x", write("x\u001bPtmux;\u001b\u001b[2J"))
        nanos = 29_999_999_999
        assertEquals("", write("still in it"))
        nanos = 30_000_000_000
        assertEquals("after", write("after"))
        assertEquals("y${copy}", write("y${wrapped(copy)}"))
        val long = "\u001b]52;c;" + "x".repeat(1 shl 20) + "\u0007"
        assertEquals("AB${copy}C", filter("A${wrapped(long)}B", wrapped(copy), "C"))
    }
}
