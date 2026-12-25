package com.tntmux.core.input

import java.io.ByteArrayOutputStream

/**
 * Filters tmux's passthrough out of a pane's output before the emulator reads it. A program in tmux
 * wraps a sequence meant for the terminal outside tmux as `ESC P tmux; <the sequence> ESC \`, with
 * each ESC in it doubled. tmux passes such a sequence on to its clients only with
 * `allow-passthrough` on, but a control client gets the pane's output as written, and the app is
 * the terminal outside. So this filter passes an OSC 52 copy on to the emulator unwrapped, where
 * the app's remote-copy rule applies to it as to a copy written directly. It drops anything else,
 * as tmux drops it by default, so it's never drawn in the pane. The program recordings show both
 * cases: Codex's `/copy` wraps its OSC 52 this way, and Copilot CLI's status (OSC 7501) and
 * OpenCode's terminal queries arrive wrapped too.
 *
 * Feed it one pane's output in order, one write at a time. It holds an envelope split across writes
 * until the envelope ends. It reads the envelope's body as tmux's input.c does: ESC followed by any
 * byte but `\` is that byte, and `ESC \` ends the envelope. tmux gives up on an envelope that
 * hasn't ended 5 s after it began, by its own clock. The app sees the output after a link's delays,
 * so this filter gives up only after 30 s, when the next write arrives, and reads that write
 * afresh. It drops an envelope longer than tmux's default limit for a control string whole. It
 * passes a copy on only when the envelope holds exactly one OSC 52, ended by BEL or ST, and then
 * only the copy's printable ASCII, ended by BEL, so no control character in it moves the cursor, as
 * none moves tmux's.
 *
 * In the app, this filter runs second. The core filters each pane's live output first
 * (crates/tntmux-core/src/control/passthrough.rs), so every byte that reaches this filter in the
 * app has passed the core's, which unwraps or drops each envelope it reads. This filter alone
 * filters the raw program recordings that the programs module's replay test writes (ProgramReplay).
 * The two filters differ. The core's filter streams a copy as it arrives; abandons an envelope at
 * an ESC followed by anything but ESC or `\`, and renders the rest; passes a copy's bytes unchanged
 * up to the copy's own terminator, and drops what follows it in the envelope; needs no timer; and
 * cancels a copy that an abandoned or oversized envelope cuts short with CAN.
 */
class TmuxPassthrough(private val nanos: () -> Long = System::nanoTime) {
    private var state = OUTSIDE
    // The prefix matched so far, or the envelope's body.
    private var held = ByteArrayOutputStream()
    private var overflowed = false
    private var began = 0L

    /**
     * Returns [bytes] as the emulator should see them: the same array where they can't hold or
     * start an envelope.
     */
    fun filter(bytes: ByteArray): ByteArray {
        if (state >= INSIDE && nanos() - began >= TIMEOUT_NANOS) end()
        if (state == OUTSIDE && !mayStart(bytes)) return bytes
        val out = ByteArrayOutputStream(bytes.size)
        var index = 0
        while (index < bytes.size) {
            if (state == OUTSIDE) {
                var end = index
                while (end < bytes.size && bytes[end] != ESC) end++
                out.write(bytes, index, end - index)
                index = end
            }
            if (index < bytes.size) accept(bytes[index++], out)
        }
        return out.toByteArray()
    }

    // Whether [bytes] could start an envelope: an ESC before a P, or at their end.
    private fun mayStart(bytes: ByteArray): Boolean =
        bytes.indices.any { bytes[it] == ESC && (it == bytes.lastIndex || bytes[it + 1] == P) }

    private fun accept(byte: Byte, out: ByteArrayOutputStream) {
        when (state) {
            OUTSIDE ->
                if (byte == ESC) {
                    held.write(byte.toInt())
                    state = PREFIX
                } else out.write(byte.toInt())
            PREFIX ->
                if (byte == ENVELOPE[held.size()]) {
                    held.write(byte.toInt())
                    if (held.size() == ENVELOPE.size) {
                        held.reset()
                        began = nanos()
                        state = INSIDE
                    }
                } else {
                    // Not an envelope: what it held goes on as it came, and this byte is read
                    // afresh.
                    held.writeTo(out)
                    held.reset()
                    state = OUTSIDE
                    accept(byte, out)
                }
            INSIDE -> if (byte == ESC) state = ESCAPED else keep(byte)
            else ->
                if (byte == BACKSLASH) { // ESCAPED
                    if (!overflowed)
                        COPY.matchEntire(String(held.toByteArray(), Charsets.ISO_8859_1))?.let {
                            copy ->
                            val printable = copy.groupValues[1].filter { it in ' '..'~' }
                            out.write("\u001b]52;$printable\u0007".toByteArray(Charsets.ISO_8859_1))
                        }
                    end()
                } else {
                    keep(byte)
                    state = INSIDE
                }
        }
    }

    private fun keep(byte: Byte) {
        if (held.size() < LIMIT) held.write(byte.toInt()) else overflowed = true
    }

    // Ends the envelope, with a new buffer so that a long envelope's buffer isn't kept.
    private fun end() {
        held = ByteArrayOutputStream()
        overflowed = false
        state = OUTSIDE
    }

    private companion object {
        const val OUTSIDE = 0
        const val PREFIX = 1
        const val INSIDE = 2
        const val ESCAPED = 3
        const val ESC: Byte = 0x1b
        const val P = 'P'.code.toByte()
        const val BACKSLASH = '\\'.code.toByte()
        @JvmField val ENVELOPE = "\u001bPtmux;".toByteArray(Charsets.ISO_8859_1)
        // One OSC 52, ended by BEL or ST: its selection and data.
        @JvmField val COPY = Regex("\u001b]52;([^\u001b\u0007]*)(?:\u0007|\u001b\\\\)")
        // LIMIT is tmux's default input-buffer-size (input.c). TIMEOUT_NANOS allows an envelope 30
        // s, where tmux's own
        // timer allows 5: enough for an envelope of LIMIT bytes over a 35 KB/s link, so a slow link
        // doesn't end an
        // envelope that tmux read whole.
        const val LIMIT = 1 shl 20
        const val TIMEOUT_NANOS = 30_000_000_000L
    }
}
