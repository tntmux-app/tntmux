package com.tntmux.core.input

/** The same assertions run in JUnit coverage and the isolated fault replay. */
internal class PasteModeSubject(val accept: (ByteArray) -> Unit, val bracketed: () -> Boolean)

internal object PasteModeContract {
    class Violation(message: String) : AssertionError(message)

    private fun assertContract(condition: Boolean, message: () -> String) {
        if (!condition) throw Violation(message())
    }

    private const val ESC = "\u001b"
    private const val ON = "$ESC[?2004h"
    private const val OFF = "$ESC[?2004l"

    fun policy(factory: () -> PasteModeSubject) {
        val subject = factory()
        assertContract(subject.bracketed()) { "an unknown mode must protect multiline paste" }
        subject.accept(OFF.encodeToByteArray())
        assertContract(!subject.bracketed()) { "explicit disable must not wrap paste" }
        subject.accept(ON.encodeToByteArray())
        assertContract(subject.bracketed()) { "enable must wrap paste" }
    }

    fun csiBoundaries(factory: () -> PasteModeSubject) {
        // Restarting any partially parsed control must discard its lexical state.
        for (prefix in listOf(ESC, "$ESC[", "$ESC[?20", "$ESC[?2004!")) {
            expect(factory, OFF, prefix + ON, true)
            expect(factory, ON, prefix + OFF, false)
        }
        for (sequence in
            listOf(
                "$ESC[=2004l",
                "$ESC[<2004l",
                "$ESC[>2004l",
                "$ESC[?2004!l",
                "$ESC[?2004M",
                "$ESC[?1l",
                "$ESC[?l",
                "$ESC[#p",
                "$ESC[!q",
                "$ESC[?2004!\u0080l",
                "$ESC[?2004!0l",
            )) expect(factory, ON, sequence, true)
        // Previously committed parameters must not leak into the next CSI.
        expect(factory, OFF, ON + "$ESC[?1l", true)
        expect(factory, ON, OFF + "$ESC[?1h", false)
        expect(factory, OFF, "$ESC[?2147485652h", true)
        expect(factory, ON, "$ESC[!p", false)
        for (cancel in listOf('\u0018', '\u001a')) {
            for (prefix in listOf(ESC, "$ESC[", "$ESC[?2004", "$ESC[?2004!")) {
                expect(factory, ON, "$prefix${cancel}l", true)
                expect(factory, OFF, "$prefix${cancel}h", false)
            }
        }
        for (control in listOf('\u0001', '\u001f')) {
            for (sequence in
                listOf(
                    "$ESC$control[?2004h",
                    "$ESC[$control?2004h",
                    "$ESC[?20${control}04h",
                )) expect(factory, OFF, sequence, true)
            expect(factory, ON, "$ESC[!${control}p", false)
        }
    }

    fun escapeBoundaries(factory: () -> PasteModeSubject) {
        for (finalByte in listOf('[', ']', 'P', 'X', '^', '_', 'c', '0', '~')) {
            expect(factory, ON, "$ESC $finalByte?2004l", true)
            // A completed escape must not swallow the following real CSI.
            expect(factory, OFF, "$ESC $finalByte" + ON, true)
        }
        expect(factory, OFF, "$ESC\u0080[?2004h", true)
        expect(factory, OFF, "$ESC~[?2004h", false)
        expect(factory, ON, "$ESC$ESC" + "c", false)
    }

    fun stringBoundaries(factory: () -> PasteModeSubject) {
        // DCS before its final and OSC/DCS/SOS/PM/APC payloads have different ST rules.
        for (prefix in
            listOf(
                "$ESC]payload",
                "${ESC}Pqpayload",
                "${ESC}Xpayload",
                "$ESC^payload",
                "${ESC}_payload",
                "${ESC}P",
            )) {
            expect(factory, ON, prefix + "$ESC [?2004l", true)
            expect(factory, OFF, prefix + "$ESC\u0080[?2004h", true)
            expect(factory, ON, prefix + "$ESC\u0001c", false)
            expect(factory, ON, prefix + "$ESC${ESC}c", false)
            expect(factory, OFF, prefix + "$ESC~[?2004h", false)
            expect(factory, OFF, prefix + "$ESC\u0007[?2004h", true)
        }
        for (prefix in listOf("$ESC]payload", "${ESC}Pqpayload", "${ESC}Xpayload")) {
            expect(factory, OFF, prefix + "$ESC\\" + ON, true)
        }
    }

    fun all(factory: () -> PasteModeSubject) {
        policy(factory)
        csiBoundaries(factory)
        escapeBoundaries(factory)
        stringBoundaries(factory)
    }

    private fun expect(
        factory: () -> PasteModeSubject,
        initial: String,
        sequence: String,
        bracketed: Boolean,
    ) {
        val bytes = sequence.encodeToByteArray()
        // Every two-chunk boundary plus fully bytewise input; the final paste policy matters.
        for (split in 0..bytes.size) {
            val subject = factory()
            subject.accept(initial.encodeToByteArray())
            subject.accept(bytes.copyOfRange(0, split))
            subject.accept(bytes.copyOfRange(split, bytes.size))
            verify(subject, bracketed, "$sequence split $split")
        }
        val subject = factory()
        subject.accept(initial.encodeToByteArray())
        bytes.forEach { subject.accept(byteArrayOf(it)) }
        verify(subject, bracketed, "$sequence bytewise")
    }

    private fun verify(subject: PasteModeSubject, bracketed: Boolean, label: String) {
        assertContract(subject.bracketed() == bracketed) {
            "$label: expected ${if (bracketed) "a bracketed" else "a plain"} paste"
        }
    }
}
