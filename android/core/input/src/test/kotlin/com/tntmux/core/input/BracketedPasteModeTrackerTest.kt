package com.tntmux.core.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BracketedPasteModeTrackerTest {

    private fun assertModeAcrossEverySplit(
        initial: ByteArray,
        sequence: ByteArray,
        expected: Boolean,
        label: String,
    ) {
        for (split in 0..sequence.size) {
            val tracker = BracketedPasteModeTracker()
            tracker.accept(initial)
            tracker.accept(sequence.copyOfRange(0, split))
            tracker.accept(sequence.copyOfRange(split, sequence.size))
            assertEquals("$label at split $split", expected, tracker.useBracketedPaste)
        }
        val bytewise = BracketedPasteModeTracker()
        bytewise.accept(initial)
        sequence.forEach { bytewise.accept(byteArrayOf(it)) }
        assertEquals("$label bytewise", expected, bytewise.useBracketedPaste)
    }

    @Test
    fun `bracketed paste tracker handles fragmentation resets and control string traps`() {
        val tracker = BracketedPasteModeTracker()
        assertTrue("bracketed until the program says", tracker.useBracketedPaste)

        val trapped =
            "\u001b]title-\u001b[?2004l\u0007".encodeToByteArray() +
                "\u001bPpayload-\u001b[?2004l\u001b\\".encodeToByteArray()
        tracker.accept(trapped)
        assertTrue(tracker.useBracketedPaste)

        tracker.accept("\u001b[?2004l".encodeToByteArray())
        assertFalse(tracker.useBracketedPaste)
        "\u001b[?1;2004h".encodeToByteArray().forEach { tracker.accept(byteArrayOf(it)) }
        assertTrue(tracker.useBracketedPaste)

        tracker.accept("\u001b[?2005:1l".encodeToByteArray())
        tracker.accept("\u001b[?999999999999999999l".encodeToByteArray())
        tracker.accept("\u001b[?2004\u0018l".encodeToByteArray())
        tracker.accept("\u001b#c".encodeToByteArray())
        assertTrue(tracker.useBracketedPaste)

        tracker.accept(byteArrayOf(0x9b.toByte()) + "?2004l".encodeToByteArray())
        assertTrue(tracker.useBracketedPaste)

        tracker.accept("\u001b[?2004h".encodeToByteArray())
        tracker.accept("\u001b[0;1!p".encodeToByteArray())
        assertFalse(tracker.useBracketedPaste)
        tracker.accept("\u001b[?2004h\u001bc".encodeToByteArray())
        assertFalse(tracker.useBracketedPaste)
    }

    @Test
    fun `csi phases subparameters and per argument bounds match libvterm`() {
        val cases =
            listOf(
                Triple(
                    "\u001b[?2004l".encodeToByteArray(),
                    "\u001b[?2004:1h".encodeToByteArray(),
                    true,
                ),
                Triple(
                    "\u001b[?2004h".encodeToByteArray(),
                    "\u001b[?1:2004l".encodeToByteArray(),
                    false,
                ),
                Triple(
                    "\u001b[?2004l".encodeToByteArray(),
                    "\u001b[?1000001;2004h".encodeToByteArray(),
                    true,
                ),
                Triple(
                    "\u001b[?2004h".encodeToByteArray(),
                    "\u001b[?999999999999999999;2004l".encodeToByteArray(),
                    false,
                ),
                Triple(
                    "\u001b[?2004h".encodeToByteArray(),
                    "\u001b[!0p".encodeToByteArray(),
                    true,
                ),
                Triple(
                    "\u001b[?2004h".encodeToByteArray(),
                    "\u001b[!;p".encodeToByteArray(),
                    true,
                ),
                Triple(
                    "\u001b[?2004l".encodeToByteArray(),
                    "\u001b[??2004h".encodeToByteArray(),
                    false,
                ),
                Triple(
                    "\u001b[?2004l".encodeToByteArray(),
                    "\u001b[1?2004h".encodeToByteArray(),
                    false,
                ),
                Triple(
                    "\u001b[?2004h".encodeToByteArray(),
                    "\u001b[!!p".encodeToByteArray(),
                    true,
                ),
                Triple(
                    "\u001b[?2004h".encodeToByteArray(),
                    "\u001b[0;1!p".encodeToByteArray(),
                    false,
                ),
                Triple(
                    "\u001b[?2004l".encodeToByteArray(),
                    "\u001b[?2147485652h".encodeToByteArray(),
                    true,
                ),
                Triple(
                    "\u001b[?2004h".encodeToByteArray(),
                    "\u001b[?2147485652l".encodeToByteArray(),
                    false,
                ),
                Triple(
                    "\u001b[?2004l".encodeToByteArray(),
                    "\u001b[?4294969300h".encodeToByteArray(),
                    true,
                ),
                Triple(
                    "\u001b[?2004l".encodeToByteArray(),
                    "\u001b[?2147485653h".encodeToByteArray(),
                    false,
                ),
                Triple(
                    "\u001b[?2004l".encodeToByteArray(),
                    "\u001b[?1;2147485652;3h".encodeToByteArray(),
                    true,
                ),
                Triple(
                    "\u001b[?2004h".encodeToByteArray(),
                    "\u001b[?3;2147485652;1l".encodeToByteArray(),
                    false,
                ),
                Triple(
                    "\u001b[?2004l".encodeToByteArray(),
                    "\u001b[?1:2147485652:3h".encodeToByteArray(),
                    true,
                ),
            )

        cases.forEachIndexed { index, (initial, sequence, expected) ->
            assertModeAcrossEverySplit(
                initial = initial,
                sequence = sequence,
                expected = expected,
                label = "CSI phase parity $index ${sequence.contentToString()}",
            )
        }

        assertModeAcrossEverySplit(
            initial = "\u001b[?2004l".encodeToByteArray(),
            sequence = ("\u001b[?" + "9".repeat(1024) + ";2004h").encodeToByteArray(),
            expected = true,
            label = "long bounded argument preserves later mode",
        )
    }

    @Test
    fun `esc bel from every control string retains libvterm pending escape`() {
        val stringIntroducers = listOf("\u001b]", "\u001bP", "\u001bX", "\u001b^", "\u001b_")
        stringIntroducers.forEach { introducer ->
            assertModeAcrossEverySplit(
                initial = "\u001b[?2004l".encodeToByteArray(),
                sequence = (introducer + "payload\u001b\u0007[?2004h").encodeToByteArray(),
                expected = true,
                label = "ESC BEL pending set ${introducer.encodeToByteArray().contentToString()}",
            )
            assertModeAcrossEverySplit(
                initial = "\u001b[?2004h".encodeToByteArray(),
                sequence = (introducer + "payload\u001b\u0007[?2004l").encodeToByteArray(),
                expected = false,
                label = "ESC BEL pending reset ${introducer.encodeToByteArray().contentToString()}",
            )
            assertModeAcrossEverySplit(
                initial = "\u001b[?2004h".encodeToByteArray(),
                sequence = (introducer + "payload\u0007[?2004l").encodeToByteArray(),
                expected = true,
                label =
                    "direct BEL has no pending ESC ${introducer.encodeToByteArray().contentToString()}",
            )
        }

        assertModeAcrossEverySplit(
            initial = "\u001b[?2004l".encodeToByteArray(),
            sequence = "\u001bP\u001b\u0007[?2004h".encodeToByteArray(),
            expected = true,
            label = "ESC BEL pending set from DCS command prefix",
        )
        assertModeAcrossEverySplit(
            initial = "\u001b[?2004h".encodeToByteArray(),
            sequence = "\u001bP\u001b\u0007[?2004l".encodeToByteArray(),
            expected = false,
            label = "ESC BEL pending reset from DCS command prefix",
        )
    }

    @Test
    fun `bracketed paste tracker keeps utf8 text out of c1 controls across every split`() {
        val textTraps = buildList {
            // Two-byte scalars whose continuation covers every C1 control
            // value recognized by the tracker (SOS through APC).
            for (continuation in 0x98..0x9f) {
                add(byteArrayOf(0xc3.toByte(), continuation.toByte()))
            }
            // Valid three- and four-byte scalars with C1-valued
            // continuations in different positions.
            add("ရ".encodeToByteArray())
            add(String(Character.toChars(0x201b)).encodeToByteArray())
            add(String(Character.toChars(0x26c0)).encodeToByteArray())
            add("🙂".encodeToByteArray())
        }

        textTraps.forEach { scalar ->
            val trap = scalar + "?2004l".encodeToByteArray()
            for (split in 0..trap.size) {
                val tracker = BracketedPasteModeTracker()
                tracker.accept("\u001b[?2004h".encodeToByteArray())
                tracker.accept(trap.copyOfRange(0, split))
                tracker.accept(trap.copyOfRange(split, trap.size))
                assertTrue(
                    "valid UTF-8 changed mode at split $split for ${scalar.contentToString()}",
                    tracker.useBracketedPaste,
                )
            }

            val bytewise = BracketedPasteModeTracker()
            bytewise.accept("\u001b[?2004h".encodeToByteArray())
            trap.forEach { bytewise.accept(byteArrayOf(it)) }
            assertTrue(bytewise.useBracketedPaste)
        }

        val rawCsiIsTextInUtf8Mode = BracketedPasteModeTracker()
        rawCsiIsTextInUtf8Mode.accept("\u001b[?2004h".encodeToByteArray())
        rawCsiIsTextInUtf8Mode.accept(byteArrayOf(0x9b.toByte()) + "?2004l".encodeToByteArray())
        assertTrue(rawCsiIsTextInUtf8Mode.useBracketedPaste)

        val malformedUtf8RemainsText = BracketedPasteModeTracker()
        malformedUtf8RemainsText.accept("\u001b[?2004h".encodeToByteArray())
        malformedUtf8RemainsText.accept(byteArrayOf(0xe0.toByte(), 0x9b.toByte()))
        malformedUtf8RemainsText.accept("?2004l".encodeToByteArray())
        assertTrue(malformedUtf8RemainsText.useBracketedPaste)
    }

    @Test
    fun `bracketed paste tracker cancels every fragmented parser state and ignores embedded c0`() {
        val stringIntroducers = listOf("\u001b]", "\u001bP", "\u001bX", "\u001b^", "\u001b_")
        for (cancel in listOf(0x18, 0x1a)) {
            stringIntroducers.forEach { introducer ->
                listOf("payload", "payload\u001b").forEach { body ->
                    val tracker = BracketedPasteModeTracker()
                    tracker.accept("\u001b[?2004l".encodeToByteArray())
                    val sequence =
                        introducer.encodeToByteArray() +
                            body.encodeToByteArray() +
                            byteArrayOf(cancel.toByte()) +
                            "\u001b[?2004h".encodeToByteArray()
                    sequence.forEach { tracker.accept(byteArrayOf(it)) }
                    assertTrue(
                        "cancel $cancel failed for ${introducer.encodeToByteArray().contentToString()} / $body",
                        tracker.useBracketedPaste,
                    )
                }
            }

            listOf("\u001b[?20", "\u001b[?2004 ", "\u001b#").forEach { prefix ->
                val tracker = BracketedPasteModeTracker()
                tracker.accept("\u001b[?2004l".encodeToByteArray())
                val sequence =
                    prefix.encodeToByteArray() +
                        byteArrayOf(cancel.toByte()) +
                        "\u001b[?2004h".encodeToByteArray()
                sequence.forEach { tracker.accept(byteArrayOf(it)) }
                assertTrue(tracker.useBracketedPaste)
            }
        }

        val embeddedControls = BracketedPasteModeTracker()
        embeddedControls.accept("\u001b[?2004l".encodeToByteArray())
        embeddedControls.accept(
            byteArrayOf(
                0x1b,
                '['.code.toByte(),
                '?'.code.toByte(),
                '2'.code.toByte(),
                0x01,
                '0'.code.toByte(),
                0x07,
                '0'.code.toByte(),
                0x7f,
                '4'.code.toByte(),
                'h'.code.toByte(),
            ),
        )
        assertTrue(embeddedControls.useBracketedPaste)
    }

    @Test
    fun `utf8 inside csi cancels the csi across every split`() {
        val scalars =
            listOf(
                "Û".encodeToByteArray(),
                String(Character.toChars(0x201b)).encodeToByteArray(),
                "🙂".encodeToByteArray(),
                byteArrayOf(
                    0xf8.toByte(),
                    0x88.toByte(),
                    0x80.toByte(),
                    0x80.toByte(),
                    0x80.toByte(),
                ),
                byteArrayOf(
                    0xfc.toByte(),
                    0x84.toByte(),
                    0x80.toByte(),
                    0x80.toByte(),
                    0x80.toByte(),
                    0x80.toByte(),
                ),
                byteArrayOf(0xfe.toByte(), 0x9b.toByte()),
            )
        scalars.forEach { scalar ->
            listOf(
                    "\u001b[".encodeToByteArray() + scalar + "?2004l".encodeToByteArray(),
                    "\u001b[?".encodeToByteArray() + scalar + "2004l".encodeToByteArray(),
                    "\u001b[?20".encodeToByteArray() + scalar + "04l".encodeToByteArray(),
                )
                .forEachIndexed { index, trap ->
                    assertModeAcrossEverySplit(
                        initial = "\u001b[?2004h".encodeToByteArray(),
                        sequence = trap,
                        expected = true,
                        label = "UTF-8 reset trap $index ${scalar.contentToString()}",
                    )
                }
            assertModeAcrossEverySplit(
                initial = "\u001b[?2004l".encodeToByteArray(),
                sequence = "\u001b[?20".encodeToByteArray() + scalar + "04h".encodeToByteArray(),
                expected = false,
                label = "UTF-8 set trap ${scalar.contentToString()}",
            )
        }
    }

    @Test
    fun `parser controls preserve pending utf8 across every split`() {
        val parserControls =
            listOf(
                byteArrayOf(0x00),
                byteArrayOf(0x01),
                byteArrayOf(0x07),
                byteArrayOf(0x18),
                byteArrayOf(0x1a),
                byteArrayOf(0x7f),
                byteArrayOf(0x1b, '\\'.code.toByte()),
            )
        parserControls.forEach { control ->
            val scalarWithFakeReset =
                byteArrayOf(0xc3.toByte()) +
                    control +
                    byteArrayOf(0x9b.toByte()) +
                    "?2004l".encodeToByteArray()
            assertModeAcrossEverySplit(
                initial = "\u001b[?2004h".encodeToByteArray(),
                sequence = scalarWithFakeReset,
                expected = true,
                label = "C0 UTF-8 reset trap ${control.contentToString()}",
            )

            val scalarWithFakeSet =
                byteArrayOf(0xc3.toByte()) +
                    control +
                    byteArrayOf(0x9b.toByte()) +
                    "?2004h".encodeToByteArray()
            assertModeAcrossEverySplit(
                initial = "\u001b[?2004l".encodeToByteArray(),
                sequence = scalarWithFakeSet,
                expected = false,
                label = "C0 UTF-8 set trap ${control.contentToString()}",
            )
        }
    }

    @Test
    fun `non st escape cancels every control string without a terminator`() {
        val stringIntroducers = listOf("\u001b]", "\u001bP", "\u001bX", "\u001b^", "\u001b_")
        stringIntroducers.forEach { introducer ->
            val fakeResetThenRealSet =
                (introducer + "payload\u001b[?2004l\u001b[?2004h").encodeToByteArray()
            assertModeAcrossEverySplit(
                initial = "\u001b[?2004l".encodeToByteArray(),
                sequence = fakeResetThenRealSet,
                expected = true,
                label = "non-ST set ${introducer.encodeToByteArray().contentToString()}",
            )

            val fakeSetThenRealReset =
                (introducer + "payload\u001b[?2004h\u001b[?2004l").encodeToByteArray()
            assertModeAcrossEverySplit(
                initial = "\u001b[?2004h".encodeToByteArray(),
                sequence = fakeSetThenRealReset,
                expected = false,
                label = "non-ST reset ${introducer.encodeToByteArray().contentToString()}",
            )

            assertModeAcrossEverySplit(
                initial = "\u001b[?2004h".encodeToByteArray(),
                sequence = (introducer + "payload\u001bc").encodeToByteArray(),
                expected = false,
                label =
                    "RIS final after string ${introducer.encodeToByteArray().contentToString()}",
            )
        }

        assertModeAcrossEverySplit(
            initial = "\u001b[?2004h".encodeToByteArray(),
            sequence = "\u001bP\u001bc".encodeToByteArray(),
            expected = false,
            label = "RIS final after DCS command prefix",
        )

        // Libvterm is in UTF-8 mode: every isolated raw C1 byte is text.
        // A suffix that resembles mode reset therefore remains ordinary text.
        (0x80..0x9f).forEach { rawIntroducer ->
            assertModeAcrossEverySplit(
                initial = "\u001b[?2004h".encodeToByteArray(),
                sequence = byteArrayOf(rawIntroducer.toByte()) + "?2004l".encodeToByteArray(),
                expected = true,
                label = "raw C1 text $rawIntroducer",
            )
        }
        stringIntroducers.forEach { introducer ->
            assertModeAcrossEverySplit(
                initial = "\u001b[?2004h".encodeToByteArray(),
                sequence =
                    introducer.encodeToByteArray() +
                        "payload".encodeToByteArray() +
                        byteArrayOf(0x9c.toByte()) +
                        "\u001b[?2004l".encodeToByteArray(),
                expected = true,
                label = "raw ST payload ${introducer.encodeToByteArray().contentToString()}",
            )
        }
    }

    @Test
    fun `dcs command prefix does not terminate on bel or st`() {
        val prematureTerminators =
            listOf(
                byteArrayOf(0x07),
                byteArrayOf(0x1b, '\\'.code.toByte()),
            )
        prematureTerminators.forEach { terminator ->
            assertModeAcrossEverySplit(
                initial = "\u001b[?2004h".encodeToByteArray(),
                sequence =
                    "\u001bP".encodeToByteArray() +
                        terminator +
                        "\u001b[?2004l".encodeToByteArray(),
                expected = true,
                label = "DCS pre-final reset trap ${terminator.contentToString()}",
            )
            assertModeAcrossEverySplit(
                initial = "\u001b[?2004l".encodeToByteArray(),
                sequence =
                    "\u001bP".encodeToByteArray() +
                        terminator +
                        "\u001b[?2004h".encodeToByteArray(),
                expected = false,
                label = "DCS pre-final set trap ${terminator.contentToString()}",
            )
        }
    }
}
