package com.tntmux.diagnostics

import com.tntmux.terminal.termlib.TerminalLogSource
import com.tntmux.terminal.termlib.TerminalWarning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SupportDiagnosticsTest {
    @Test
    fun historyRetainsOnsetAndRecentWarningsWithElapsedTime() {
        var seconds = 0L
        val history = DiagnosticHistory { seconds++ }
        assertEquals(emptyList<String>(), history.snapshot())
        for (entry in 0 until 130) history.appendNative("warning $entry")
        val previous = history.snapshot()
        assertEquals("+130s warning 130", history.appendNative("warning 130"))
        val onset = (0..7).map { "+${it}s warning $it" }
        assertEquals(onset + (10..129).map { "+${it}s warning $it" }, previous)
        assertEquals(onset + (11..130).map { "+${it}s warning $it" }, history.snapshot())
    }

    @Test
    fun androidWarningStormDoesNotThrottleNativeRecords() {
        var seconds = 0L
        val history = DiagnosticHistory { seconds }
        val label = "termlib.warning tag=InlineImageProtocol"
        repeat(16) {
            assertEquals(
                "+0s $label",
                history.appendAndroid(
                    TerminalWarning.TERMLIB_WARNING,
                    TerminalLogSource.INLINE_IMAGE_PROTOCOL,
                ),
            )
        }

        seconds = 9
        repeat(200) {
            assertNull(
                history.appendAndroid(
                    TerminalWarning.TERMLIB_WARNING,
                    TerminalLogSource.INLINE_IMAGE_PROTOCOL,
                ),
            )
        }
        assertEquals("+9s native warning", history.appendNative("native warning"))
        assertEquals(17, history.snapshot().size)

        seconds = 10
        val resumed =
            history.appendAndroid(
                TerminalWarning.TERMLIB_WARNING,
                TerminalLogSource.INLINE_IMAGE_PROTOCOL,
            )
        assertEquals("+10s $label suppressed=200", resumed)
        assertEquals(
            "+10s renderer.shader_compile_failed",
            history.appendAndroid(TerminalWarning.SHADER_COMPILE, null),
        )
        assertEquals(
            listOf("+9s native warning", resumed, "+10s renderer.shader_compile_failed"),
            history.snapshot().takeLast(3),
        )
    }
}
