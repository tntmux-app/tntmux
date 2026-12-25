package com.tntmux

import android.os.Looper
import androidx.activity.compose.setContent
import androidx.lifecycle.setViewTreeLifecycleOwner
import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.testing.install
import com.tntmux.core.testing.writeOutput
import com.tntmux.core.workspace.TerminalOwnedBaseline
import com.tntmux.ffi.CursorState
import com.tntmux.ffi.CursorStyle
import com.tntmux.ffi.PaneSnapshot
import com.tntmux.programs.Neovim
import com.tntmux.terminal.api.ProgramInput
import com.tntmux.terminal.api.screens
import com.tntmux.terminal.engine.REMOTE_COPY_CHARS
import com.tntmux.terminal.engine.TermlibTerminalEngineFactory
import com.tntmux.terminal.engine.visibleTextForTesting
import com.tntmux.terminal.termlib.cellRecordRoundTripsForTesting
import com.tntmux.terminal.termlib.cellsForTesting
import com.tntmux.terminal.termlib.chromeForTesting
import com.tntmux.terminal.termlib.cursorForTesting
import com.tntmux.terminal.termlib.historyWatchedForTesting
import com.tntmux.terminal.termlib.hyperlinksForTesting
import com.tntmux.terminal.termlib.isClosedForTesting
import com.tntmux.terminal.termlib.placementsForTesting
import com.tntmux.terminal.termlib.previewForTesting
import com.tntmux.terminal.termlib.renderProbeForTesting
import com.tntmux.terminal.termlib.setOutputLimit
import com.tntmux.terminal.termlib.setPresentationActive
import com.tntmux.terminal.termlib.surfaceViewForTesting
import com.tntmux.terminal.termlib.terminalNextOutputBeat
import com.tntmux.terminal.termlib.terminalOutputBeat
import com.tntmux.terminal.termlib.terminalSnapshotIntervalNanos
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.connectbot.terminal.TerminalEmulator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** termlib's engine as the app presents it: publication, pacing, output limits, and replay. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class TerminalEngineRenderingTest : AppRobolectricHostTest() {

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun glDesktopTerminalsPublishWhileTheirWindowIsStartedAndTakeTheirGrids() {
        // A View screen: onMain, not Compose's runOnIdle (the output limit is Compose state).
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        val engine = TermlibTerminalEngineFactory.create {}
        engine.install(
            PaneSnapshot(
                7u,
                0u,
                0u,
                40u,
                24u,
                false,
                listOf("hello".encodeToByteArray()),
                byteArrayOf(),
            ),
        )
        val emulator = engine.emulator.value!!
        val probe = emulator.renderProbeForTesting()
        // As the app presents a pane it shows.
        engine.onEmulatorPresented(emulator)
        val owner =
            object : androidx.lifecycle.LifecycleOwner {
                override val lifecycle = androidx.lifecycle.LifecycleRegistry(this)
            }
        var desktop: com.tntmux.terminal.gl.TerminalGlDesktopView? = null
        try {
            val terminal = onMain {
                owner.lifecycle.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
                desktop =
                    com.tntmux.terminal.gl.TerminalGlDesktopView(activity.get()).also {
                        it.setViewTreeLifecycleOwner(owner)
                        activity.get().setContentView(it)
                    }
                desktop!!.terminal(emulator, 16f)
            }
            onMain {
                assertNotNull("its surface, below the window", desktop!!.surfaceViewForTesting())
                terminal.size(10, 30)
                terminal.place(5f, 6f, 5, 6, 305, 206, 2f)
                assertEquals(
                    listOf(listOf(2f, 5f, 6f, 305f, 206f)),
                    desktop!!.placementsForTesting(),
                )
                assertEquals(
                    "cells at a fixed text size",
                    com.tntmux.terminal.gl
                        .TerminalFontGeometry(
                            android.graphics.Typeface.MONOSPACE,
                        )
                        .cellWidth(16f),
                    terminal.cellWidth,
                )
            }
            compose.waitUntil(2_000) {
                emulator.dimensions.rows == 10 && emulator.dimensions.columns == 30
            }
            val display = onMain {
                terminalSnapshotIntervalNanos(activity.get().window.decorView.display.refreshRate)
            }
            onMain {
                assertEquals("output at the display's pace", display, probe.snapshotIntervalNanos)
            }
            onMain { emulator.setOutputLimit(10) }
            // The limit reaches the snapshot thread on its own time.
            compose.waitUntil(2_000) {
                frame()
                onMain { probe.snapshotIntervalNanos == 100_000_000L }
            }
            onMain {
                assertEquals(
                    "a slowed tile publishes at its limit",
                    100_000_000L,
                    probe.snapshotIntervalNanos,
                )
                assertTrue(probe.snapshotOnBeat)
                emulator.setOutputLimit(null)
            }
            compose.waitUntil(2_000) {
                frame()
                onMain { probe.snapshotIntervalNanos == display }
            }
            // A stopped window publishes nothing, and starting again publishes what was written
            // meanwhile.
            waitOnSnapshotPacing(3 * 17L)
            onMain { owner.lifecycle.currentState = androidx.lifecycle.Lifecycle.State.CREATED }
            val built = probe.builtSnapshots
            onMain {
                runBlocking {
                    repeat(20) { engine.writeOutput("\r\u001b[2Kstopped-$it".encodeToByteArray()) }
                }
            }
            // Six frames' callbacks and five real-time snapshot intervals: a stopped window that
            // still
            // published would show it here (Compose's clock drives neither).
            onMain { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100)) }
            waitOnSnapshotPacing(5 * 17L)
            onMain {
                assertEquals("no snapshots while stopped", built, probe.builtSnapshots)
                owner.lifecycle.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
            }
            compose.waitUntil(5_000) {
                probe.builtSnapshots > built &&
                    engine.visibleTextForTesting().contains("stopped-19")
            }
            // A batch reaches a frame whole: chrome, preview, places, and releases together.
            val chrome = com.tntmux.terminal.gl.TerminalGlChrome(0xFF101010.toInt(), emptyList())
            val preview = com.tntmux.terminal.gl.TerminalGlPreview(1.5f, -4f, 9f)
            val second = onMain { desktop!!.terminal(emulator, 18f) }
            onMain {
                desktop!!.update {
                    second.place(7f, 8f, 7, 8, 307, 208, 3f)
                    desktop!!.setChrome(chrome)
                    desktop!!.setPreview(preview)
                    terminal.release()
                    assertEquals(
                        "nothing mid-batch",
                        listOf(listOf(2f, 5f, 6f, 305f, 206f)),
                        desktop!!.placementsForTesting(),
                    )
                    assertNotSame(chrome, desktop!!.chromeForTesting())
                    assertEquals(
                        com.tntmux.terminal.gl.TerminalGlPreview.NONE,
                        desktop!!.previewForTesting(),
                    )
                }
                assertTrue(terminal.released)
                assertEquals(
                    "all at its end",
                    listOf(listOf(3f, 7f, 8f, 307f, 208f)),
                    desktop!!.placementsForTesting(),
                )
                assertSame(chrome, desktop!!.chromeForTesting())
                assertEquals(preview, desktop!!.previewForTesting())
                // The settled camera's places and no preview, together.
                desktop!!.update {
                    second.place(1f, 2f, 1, 2, 301, 202, 3f)
                    desktop!!.setPreview(com.tntmux.terminal.gl.TerminalGlPreview.NONE)
                    assertEquals(preview, desktop!!.previewForTesting())
                }
                assertEquals(
                    com.tntmux.terminal.gl.TerminalGlPreview.NONE,
                    desktop!!.previewForTesting(),
                )
                assertEquals(
                    listOf(listOf(3f, 1f, 2f, 301f, 202f)),
                    desktop!!.placementsForTesting(),
                )
            }
            // The emulator's other terminal still shows it: its output still publishes.
            waitOnSnapshotPacing(3 * 17L)
            val shown = probe.builtSnapshots
            onMain { runBlocking { engine.writeOutput("\r\u001b[2Kstill".encodeToByteArray()) } }
            compose.waitUntil(5_000) { probe.builtSnapshots > shown }
            // A newer terminal on the emulator released first: moving the older one's view still
            // asks for frames.
            onMain {
                desktop!!.terminal(emulator, 20f).release()
                assertTrue(
                    "the older terminal's history still asks for frames",
                    second.historyWatchedForTesting(),
                )
                runBlocking {
                    engine.writeOutput(
                        (1..60).joinToString("") { "\r\nline $it" }.encodeToByteArray(),
                    )
                }
            }
            compose.waitUntil(5_000) { second.scrollController.maxScrollback > 5 }
            // The view's place in history lasts while the emulator has a terminal here, and goes
            // with its last.
            onMain {
                second.scrollController.scrollToTop()
                val back = second.scrollController.scrollbackPosition
                assertTrue(back > 5)
                val third = desktop!!.terminal(emulator, 22f)
                assertEquals(
                    "kept for a new text size's terminal",
                    back,
                    third.scrollController.scrollbackPosition,
                )
                third.release()
                second.release()
                assertEquals(
                    "a released terminal draws nowhere",
                    emptyList<List<Float>>(),
                    desktop!!.placementsForTesting(),
                )
                val fresh = desktop!!.terminal(emulator, 18f)
                assertEquals(
                    "live again once it had none",
                    0,
                    fresh.scrollController.scrollbackPosition,
                )
                fresh.release()
            }
            waitOnSnapshotPacing(3 * 17L)
            val after = probe.builtSnapshots
            onMain { runBlocking { engine.writeOutput("\r\u001b[2Kgone".encodeToByteArray()) } }
            onMain { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100)) }
            waitOnSnapshotPacing(5 * 17L)
            onMain {
                assertEquals("nor once released", after, probe.builtSnapshots)
                val lastSurface = desktop!!.surfaceViewForTesting()
                desktop!!.release()
                assertSame(
                    "release retains the last buffer's layer until the old window detaches",
                    lastSurface,
                    desktop!!.surfaceViewForTesting(),
                )
                activity.get().setContent {}
                assertFalse(
                    "natural window detach removes the retained layer",
                    lastSurface!!.isAttachedToWindow,
                )
            }
        } finally {
            onMain {
                desktop?.release()
                activity.get().setContent {}
            }
            probe.close()
            engine.close()
        }
    }

    @Test
    fun anEnginesOutputLimitReachesEachEmulatorItPresents() {
        val engine = TermlibTerminalEngineFactory.create {}
        try {
            // Set before any screen: the first emulator takes it when presented.
            engine.setOutputLimit(10)
            engine.install(
                PaneSnapshot(
                    7u,
                    0u,
                    0u,
                    40u,
                    24u,
                    false,
                    listOf("first".encodeToByteArray()),
                    byteArrayOf(),
                ),
            )
            val first = engine.emulator.value!!
            first.renderProbeForTesting().use { probe ->
                assertNull("not presented yet", probe.outputLimit)
                engine.onEmulatorPresented(first)
                assertEquals(10, probe.outputLimit)
                engine.setOutputLimit(null)
                assertNull(probe.outputLimit)
            }
            // A replaced screen is a new emulator: presented, it keeps the tile's rate.
            engine.setOutputLimit(5)
            engine.install(
                PaneSnapshot(
                    7u,
                    0u,
                    0u,
                    40u,
                    24u,
                    false,
                    listOf("second".encodeToByteArray()),
                    byteArrayOf(),
                ),
            )
            val second = engine.emulator.value!!
            assertNotSame(first, second)
            second.renderProbeForTesting().use { probe ->
                engine.onEmulatorPresented(second)
                assertEquals(5, probe.outputLimit)
            }
        } finally {
            engine.close()
        }
    }

    @Test
    fun cappedTerminalsPublishOnOneSharedBeatAndKeepEveryBeat() = runBlocking {
        // Beats in thousandths of a frame a second: 10 fps beats every 100 ms.
        assertEquals(0L, terminalOutputBeat(0L, 10_000L))
        assertEquals(100_000_000L, terminalOutputBeat(1L, 10_000L))
        assertEquals(100_000_000L, terminalOutputBeat(100_000_000L, 10_000L))
        assertEquals(-100_000_000L, terminalOutputBeat(-150_000_000L, 10_000L))
        assertEquals(200_000_000L, terminalNextOutputBeat(100_000_000L, 10_000L))
        assertEquals(200_000_000L, terminalNextOutputBeat(199_999_999L, 10_000L))
        assertEquals(0L, terminalNextOutputBeat(-1L, 10_000L))
        // Every rate's beats count from one origin: 10 fps lands on every third 30 fps beat,
        // where a 33,333,333 ns interval would drift off it, also after weeks of uptime.
        assertEquals(33_333_334L, terminalOutputBeat(1L, 30_000L))
        for (start in listOf(0L, 3_000_000_000_000_000L)) for (n in 0L..300L) {
            val beat = start + n * 100_000_000L
            assertEquals(beat, terminalOutputBeat(beat, 30_000L))
            assertEquals(beat, terminalOutputBeat(beat - 1, 10_000L))
        }
        val engines = List(2) { TermlibTerminalEngineFactory.create {} }
        val probes = mutableListOf<com.tntmux.terminal.termlib.TerminalRenderProbe>()
        try {
            engines.forEachIndexed { index, engine ->
                engine.install(
                    PaneSnapshot(
                        7u,
                        0u,
                        0u,
                        80u,
                        24u,
                        false,
                        listOf("start-$index".encodeToByteArray()),
                        byteArrayOf(),
                    ),
                )
                val emulator = engine.emulator.value!!
                probes += emulator.renderProbeForTesting()
                engine.onEmulatorPresented(emulator)
                compose.waitUntil(2_000) { engine.visibleTextForTesting().contains("start-$index") }
            }
            val interval = 400_000_000L
            probes.forEach { it.setSnapshotIntervalForTesting(interval, beatMilliFps = 2_500L) }
            // Just after a beat, so output 100 ms apart on two terminals precedes the next one.
            while (
                Math.floorMod(System.nanoTime(), interval) !in 5_000_000L until 50_000_000L
            ) waitOnSnapshotPacing(2)
            val written = System.nanoTime()
            engines[0].writeOutput("\r\nfirst".encodeToByteArray())
            waitOnSnapshotPacing(100)
            engines[1].writeOutput("\r\nsecond".encodeToByteArray())
            compose.waitUntil(2_000) {
                engines[0].visibleTextForTesting().contains("first") &&
                    engines[1].visibleTextForTesting().contains("second")
            }
            val runs = probes.map { it.lastSnapshotRunNanos }
            assertTrue(
                "$runs wait for the beat after $written",
                runs.all { it >= terminalOutputBeat(written, 2_500L) },
            )
            assertEquals(
                "both publish on one beat: $runs",
                1,
                runs.map { Math.floorDiv(it, interval) }.distinct().size,
            )
            // Streaming output keeps every beat (a snapshot per beat, not per two).
            val beatNanos = 125_000_000L
            probes[0].setSnapshotIntervalForTesting(beatNanos, beatMilliFps = 8_000L)
            val built = probes[0].builtSnapshots
            val start = System.nanoTime()
            var line = 0
            while (System.nanoTime() - start < 1_500_000_000L) {
                engines[0].writeOutput("\r\nstream-${line++}".encodeToByteArray())
                waitOnSnapshotPacing(10)
            }
            val beats = (System.nanoTime() - start) / beatNanos
            val snapshots = probes[0].builtSnapshots - built
            assertTrue(
                "$snapshots snapshots in $beats beats",
                snapshots in beats * 2 / 3..beats + 1,
            )
        } finally {
            probes.forEach { it.close() }
            engines.forEach { it.close() }
        }
    }

    @Test
    fun anEarlierSnapshotRunSupersedesTheHeldOneWithoutASecondChain() = runBlocking {
        val engine = TermlibTerminalEngineFactory.create {}
        try {
            engine.install(
                PaneSnapshot(
                    7u,
                    0u,
                    0u,
                    80u,
                    24u,
                    false,
                    listOf("start".encodeToByteArray()),
                    byteArrayOf(),
                ),
            )
            val emulator = engine.emulator.value!!
            emulator.renderProbeForTesting().use { probe ->
                engine.onEmulatorPresented(emulator)
                compose.waitUntil(2_000) { engine.visibleTextForTesting().contains("start") }
                val slow = 300_000_000L
                probe.setSnapshotIntervalForTesting(slow)
                engine.writeOutput("\r\nfirst".encodeToByteArray())
                compose.waitUntil(2_000) { engine.visibleTextForTesting().contains("first") }
                // Held for the slow interval, then released early by a shorter one (interaction).
                engine.writeOutput("\r\nsecond".encodeToByteArray())
                probe.setSnapshotIntervalForTesting(5_000_000L)
                compose.waitUntil(2_000) { engine.visibleTextForTesting().contains("second") }
                probe.setSnapshotIntervalForTesting(slow)
                // The held run is superseded: streaming output keeps one snapshot per interval.
                val built = probe.builtSnapshots
                val start = System.nanoTime()
                var line = 0
                while (System.nanoTime() - start < 1_500_000_000L) {
                    engine.writeOutput("\r\nstream-${line++}".encodeToByteArray())
                    waitOnSnapshotPacing(10)
                }
                val elapsed = System.nanoTime() - start
                val snapshots = probe.builtSnapshots - built
                assertTrue(
                    "$snapshots snapshots in ${elapsed / 1_000_000} ms at one per ${slow / 1_000_000} ms",
                    snapshots <= elapsed / slow + 2,
                )
            }
        } finally {
            engine.close()
        }
    }

    @Test
    fun nativeDisplayWorkIsDormantWhenHidden() = runBlocking {
        val engine = TermlibTerminalEngineFactory.create {}
        try {
            engine.install(
                PaneSnapshot(
                    7u,
                    0u,
                    0u,
                    80u,
                    24u,
                    false,
                    listOf("initial".encodeToByteArray()),
                    byteArrayOf(),
                ),
            )
            val emulator = engine.emulator.value!!
            emulator.renderProbeForTesting().use { probe ->
                repeat(100) { engine.writeOutput("\r\u001b[2Khidden-$it".encodeToByteArray()) }
                assertEquals(0L, probe.scheduledSnapshots)
                assertEquals(0L, probe.builtSnapshots)
                assertFalse(engine.visibleTextForTesting().contains("hidden-99"))
                engine.onEmulatorPresented(emulator)
                compose.waitUntil(2_000) { engine.visibleTextForTesting().contains("hidden-99") }
                assertEquals(1L, probe.scheduledSnapshots)
                assertEquals(1L, probe.builtSnapshots)
                engine.writeOutput("\u001b[12;4HX".encodeToByteArray())
                compose.waitUntil(2_000) { probe.builtSnapshots > 1L }
                assertTrue(engine.visibleTextForTesting().contains("X"))
                engine.onEmulatorDismissed(emulator)
                val scheduled = probe.scheduledSnapshots
                val built = probe.builtSnapshots
                repeat(100) { engine.writeOutput("\r\u001b[2Kparked-$it".encodeToByteArray()) }
                assertEquals(scheduled, probe.scheduledSnapshots)
                assertEquals(built, probe.builtSnapshots)
                engine.onEmulatorPresented(emulator)
                compose.waitUntil(2_000) { engine.visibleTextForTesting().contains("parked-99") }
                assertEquals(scheduled + 1, probe.scheduledSnapshots)
                assertEquals(built + 1, probe.builtSnapshots)
                engine.onEmulatorDismissed(emulator)
            }
        } finally {
            engine.close()
        }
    }

    @Test
    fun styledWideCombinedAndEmojiCellsReadBackExactlyFromTheirRecordsOnScreenAndInScrollback() =
        runBlocking {
            val engine = TermlibTerminalEngineFactory.create {}
            try {
                engine.install(
                    PaneSnapshot(
                        id = 7u,
                        x = 0u,
                        y = 0u,
                        width = 30u,
                        height = 4u,
                        paused = false,
                        seedRows = listOf(ByteArray(0)),
                        deltas = ByteArray(0),
                    ),
                )
                engine.emulator.value!!.setPresentationActive(true)
                val styled =
                    "\u001b[1;4;38;5;196;48;2;1;2;3mbold\u001b[0m 漢字 e\u0301 \uD83D\uDC69\u200D\uD83D\uDCBB " +
                        "\u001b[3;9;7mrev\u001b[0m\u001b[38;2;9;8;7mx"
                // Eight lines on four rows: the first four are pushed into the scrollback.
                for (line in 1..8) engine.writeOutput("\r\n$line $styled".encodeToByteArray())
                engine.writeOutput("\r\nend".encodeToByteArray())
                compose.waitUntil(2_000) { engine.visibleTextForTesting().contains("end") }
                val emulator = engine.emulator.value!!
                val rows = emulator.cellRecordRoundTripsForTesting()
                assertEquals(
                    "the scrollback and the screen",
                    listOf(-6, -5, -4, -3, -2, -1, 0, 1, 2, 3),
                    rows.map { it.first },
                )
                assertEquals(emptyList<Int>(), rows.filterNot { it.second }.map { it.first })
                // Each field from its own slot, read from the scrollback and from the screen: bold
                // and
                // underline on palette red over RGB 1,2,3; a wide glyph on the default colors (bit
                // 18);
                // italic, strike and reverse; an RGB foreground.
                for (row in listOf(-1, 1)) {
                    val cells = emulator.cellsForTesting(row)
                    fun cell(text: String) = cells.first { it.startsWith("$text ") }
                    assertEquals("b 1 ffff0000 ff010203 3", cell("b"))
                    assertEquals("\u6f22 2 fff0f0f0 ff000000 40000", cell("\u6f22"))
                    assertEquals("r 1 fff0f0f0 ff000000 400a8", cell("r"))
                    assertEquals("x 1 ff090807 ff000000 40000", cell("x"))
                }
            } finally {
                engine.close()
            }
        }

    @Test
    fun nativeScreenScrollsKeepEveryRowThroughMarginsTheAlternateScreenAndResizes() = runBlocking {
        val engine = TermlibTerminalEngineFactory.create {}
        fun emulator() = engine.emulator.value!!
        fun screen() = engine.visibleTextForTesting().lines().map { it.trimEnd() }
        fun settle(text: String) =
            compose.waitUntil(2_000) { engine.visibleTextForTesting().contains(text) }
        try {
            engine.install(
                PaneSnapshot(
                    id = 7u,
                    x = 0u,
                    y = 0u,
                    width = 20u,
                    height = 5u,
                    paused = false,
                    seedRows = listOf(ByteArray(0)),
                    deltas = ByteArray(0),
                ),
            )
            emulator().setPresentationActive(true)
            // Whole-screen scrolls: one line at a time, then several.
            engine.writeOutput((1..12).joinToString("") { "\r\nline $it" }.encodeToByteArray())
            engine.writeOutput("\r\n\r\n\r\nline 15".encodeToByteArray())
            settle("line 15")
            assertEquals(listOf("line 11", "line 12", "", "", "line 15"), screen())
            // A scroll region moves only its rows: up at its bottom, down (reverse index,
            // which pushes "mid" out) at its top.
            engine.writeOutput(
                "\u001b[2;4r\u001b[4;1H\r\nmid\u001b[2;1H\u001bMtop\u001b[r".encodeToByteArray(),
            )
            settle("top")
            assertEquals(listOf("line 11", "top", "", "", "line 15"), screen())
            // The whole screen scrolled down, then up again.
            engine.writeOutput("\u001b[1;1H\u001bMfirst\u001b[5;1H\r\nlast".encodeToByteArray())
            settle("last")
            assertEquals(listOf("line 11", "top", "", "", "last"), screen())
            // The alternate screen scrolls on its own and leaves the primary rows as they were.
            engine.writeOutput(
                "\u001b[?1049h\u001b[H${(1..7).joinToString("\r\n") { "alt $it" }}"
                    .encodeToByteArray(),
            )
            settle("alt 7")
            assertEquals(listOf("alt 3", "alt 4", "alt 5", "alt 6", "alt 7"), screen())
            engine.writeOutput("\u001b[?1049l".encodeToByteArray())
            compose.waitUntil(2_000) { screen() == listOf("line 11", "top", "", "", "last") }
            // A resize after rotated scrolls keeps every row in order.
            emulator().resize(6, 20)
            engine.writeOutput("\r\nafter".encodeToByteArray())
            settle("after")
            assertEquals(listOf("line 11", "top", "", "", "last", "after"), screen())
        } finally {
            engine.close()
        }
    }

    /**
     * Each step's screen and newest scrollback rows, whose expectations were recorded from
     * unpatched libvterm: rotation must never show.
     */
    @Test
    fun nativeScreenRotationKeepsScrollbackOrderPartialRegionsMultiLineScrollsAndAlternateResizes() =
        runBlocking {
            val engine = TermlibTerminalEngineFactory.create {}
            fun emulator() = engine.emulator.value!!
            fun screen() = engine.visibleTextForTesting().lines().map { it.trimEnd() }
            fun scrollback(n: Int) =
                (1..n).map { back ->
                    emulator()
                        .cellsForTesting(-back)
                        .joinToString("") { it.substringBefore(' ') }
                        .trimEnd()
                }
            val steps = mutableListOf<String>()
            try {
                engine.install(
                    PaneSnapshot(
                        id = 7u,
                        x = 0u,
                        y = 0u,
                        width = 20u,
                        height = 5u,
                        paused = false,
                        seedRows = listOf(ByteArray(0)),
                        deltas = ByteArray(0),
                    ),
                )
                emulator().setPresentationActive(true)
                val probe = emulator().renderProbeForTesting()
                // The write is parsed when it returns; the next snapshot shows all of it, once none
                // is still due from before it (the reveal's, a resize's), which could land first.
                suspend fun step(name: String, bytes: String) {
                    compose.waitUntil(2_000) { probe.builtSnapshots == probe.scheduledSnapshots }
                    val built = probe.builtSnapshots
                    engine.writeOutput(bytes.encodeToByteArray())
                    compose.waitUntil(2_000) { probe.builtSnapshots > built }
                    steps += "$name: ${screen()} | ${scrollback(4)}"
                }
                step("lines", (1..12).joinToString("") { "\r\nL$it" })
                step("up3", "\u001b[3S")
                step("down2", "\u001b[2T")
                step("refill", "\u001b[5;1H" + (13..17).joinToString("") { "\r\nL$it" })
                step(
                    "upAll",
                    "\u001b[9S\u001b[1;1HA1\u001b[2;1HA2\u001b[3;1HA3\u001b[4;1HA4\u001b[5;1HA5",
                )
                step("topRegion", "\u001b[1;4r\u001b[4;1H\r\nT\u001b[r")
                step("bottomRegion", "\u001b[2;5r\u001b[2;1H\u001bMB\u001b[r")
                step("insertTop", "\u001b[H\u001b[LI")
                step("deleteTop", "\u001b[H\u001b[2M")
                step("sideMargins", "\u001b[?69h\u001b[2;19s\u001b[5;2H\r\nS\u001b[s\u001b[?69l")
                step("altScrolls", "\u001b[?1049h\u001b[H" + (1..8).joinToString("\r\n") { "X$it" })
                emulator().resize(3, 20)
                step("altShrink", "\r\nX9")
                emulator().resize(6, 20)
                step("altGrow", "\r\nX10")
                step("leaveAlt", "\u001b[?1049l")
                step("primaryAfter", "\r\nP")
                // upAll's scroll by more than the height sends the whole screen to history, as a
                // shorter one does.
                assertEquals(
                    listOf(
                            "lines: [L8, L9, L10, L11, L12] | [L7, L6, L5, L4]",
                            "up3: [L11, L12, , , ] | [L10, L9, L8, L7]",
                            "down2: [, , L11, L12, ] | [L10, L9, L8, L7]",
                            "refill: [L13, L14, L15, L16, L17] | [, L12, L11, ]",
                            "upAll: [A1, A2, A3, A4, A5] | [L17, L16, L15, L14]",
                            "topRegion: [A2, A3, A4, T, A5] | [A1, L17, L16, L15]",
                            "bottomRegion: [A2, B, A3, A4, T] | [A1, L17, L16, L15]",
                            "insertTop: [I, A2, B, A3, A4] | [A1, L17, L16, L15]",
                            "deleteTop: [B, A3, A4, , ] | [A2, I, A1, L17]",
                            "sideMargins: [B3, A4, A, , S] | [A2, I, A1, L17]",
                            "altScrolls: [X4, X5, X6, X7, X8] | [, , , ]",
                            "altShrink: [X7, X8, X9] | [, , , ]",
                            "altGrow: [X7, X8, X9, X10, , ] | [, , , ]",
                            "leaveAlt: [A2, X4, X5, A, , S] | [I, A1, L17, L16]",
                            "primaryAfter: [A2, P4, X5, A, , S] | [I, A1, L17, L16]",
                        )
                        .joinToString("\n"),
                    steps.joinToString("\n"),
                )
                probe.close()
            } finally {
                engine.close()
            }
        }

    @Test
    fun anEnginesEmulatorLeavesThePanesQueriesToTmuxAndSendsOnlyKeys() = runBlocking {
        val input = mutableListOf<String>()
        val engine = TermlibTerminalEngineFactory.create { input += it.decodeToString() }
        fun settle(text: String) =
            compose.waitUntil(2_000) { engine.visibleTextForTesting().contains(text) }
        // DA1 and XTVERSION, which Gemini CLI sends at start, DA2, a status and a cursor report,
        // and a size report.
        val queries = "\u001b[c\u001b[>c\u001b[>0q\u001b[5n\u001b[6n\u001b[18t"
        try {
            // In the output a new emulator replays, and in live output.
            engine.install(
                PaneSnapshot(
                    id = 7u,
                    x = 0u,
                    y = 0u,
                    width = 30u,
                    height = 4u,
                    paused = false,
                    seedRows = listOf("start".toByteArray()),
                    deltas = queries.toByteArray(),
                ),
            )
            engine.emulator.value!!.setPresentationActive(true)
            settle("start")
            engine.writeOutput("${queries}live".toByteArray())
            settle("live")
            engine.dispatch(ExtraKey.UP)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("\u001b[A"), input)
        } finally {
            engine.close()
        }
    }

    @Test
    fun nativeReplayRestoresTmuxCursorKeepsLinksOnTheirRowsAndCopiesOnlyLiveOutput() = runBlocking {
        val input = mutableListOf<ByteArray>()
        val engine = TermlibTerminalEngineFactory.create { input += it }
        val copies = mutableListOf<String>()
        val collector =
            CoroutineScope(Dispatchers.Unconfined).launch {
                engine.remoteCopies.collect { copies += it }
            }
        fun flush() = shadowOf(Looper.getMainLooper()).idle()
        fun pane(rows: List<String>, cursor: CursorState?, deltas: String = "") =
            PaneSnapshot(
                id = 7u,
                x = 0u,
                y = 0u,
                width = 30u,
                height = 4u,
                paused = false,
                seedRows = rows.map { it.toByteArray() },
                deltas = deltas.toByteArray(),
                cursor = cursor,
            )
        fun emulator() = engine.emulator.value!!
        fun present(snapshot: PaneSnapshot) {
            engine.install(snapshot)
            emulator().setPresentationActive(true)
        }
        fun settle(text: String) =
            compose.waitUntil(2_000) { engine.visibleTextForTesting().contains(text) }
        val copy = "\u001b]52;c;aGk=\u0007"
        // Codex's form inside tmux: tmux's passthrough envelope, each ESC doubled
        // (docs/program-plugins.md, "Where it plugs in").
        val wrapped = "\u001bPtmux;\u001b\u001b]52;c;aGk=\u0007\u001b\\"
        try {
            // A TUI hid and parked its cursor before this attach: the rows alone leave it after
            // `status`.
            present(
                pane(
                    listOf("> ", "", "", "status"),
                    CursorState(2u, 0u, false, true, true),
                    copy + wrapped,
                ),
            )
            settle("status")
            flush()
            assertNull(emulator().cursorForTesting())
            assertTrue(
                "A replayed copy is old output, never a new clipboard write",
                copies.isEmpty(),
            )
            assertFalse(
                "An envelope is never drawn",
                engine.visibleTextForTesting().contains("52;"),
            )
            engine.dispatch(ExtraKey.UP)
            flush()
            assertArrayEquals("\u001bOA".toByteArray(), input.last())
            // Deltas continue from tmux's cursor, not from the end of the captured rows.
            present(
                pane(
                    listOf("> ", "", "", "status"),
                    CursorState(2u, 0u, true, false, false),
                    "typed",
                ),
            )
            settle("> typed")
            assertEquals(0 to 7, emulator().cursorForTesting())
            engine.dispatch(ExtraKey.UP)
            flush()
            assertArrayEquals("\u001b[A".toByteArray(), input.last())
            engine.writeOutput(copy.toByteArray())
            flush()
            assertEquals(listOf("hi"), copies)
            // Wrapped, and split so that a write is all envelope: copied, and nothing of it drawn.
            engine.writeOutput(wrapped.take(9).toByteArray())
            engine.writeOutput(wrapped.drop(9).toByteArray())
            flush()
            assertEquals(listOf("hi", "hi"), copies)
            assertFalse(engine.visibleTextForTesting().contains("52;"))
            // libvterm already decoded the copy: text that is itself valid base64 stays intact.
            val sha = "0123456789abcdef0123456789abcdef01234567"
            for (text in listOf("test", sha)) {
                engine.writeOutput(
                    "\u001b]52;c;${java.util.Base64.getEncoder().encodeToString(text.toByteArray())}\u0007"
                        .toByteArray(),
                )
            }
            // One too large for a clip is dropped.
            val oversized = "x".repeat(REMOTE_COPY_CHARS + 1)
            engine.writeOutput(
                "\u001b]52;c;${java.util.Base64.getEncoder().encodeToString(oversized.toByteArray())}\u0007"
                    .toByteArray(),
            )
            flush()
            assertEquals(listOf("hi", "hi", "test", sha), copies)
            // OSC 8 links stay on their rows when one write scrolls past them (libvterm defers
            // scrolls).
            present(pane(emptyList(), null))
            engine.writeOutput(
                "\u001b[4;1H\u001b]8;;https://x/89\u001b\\#89\u001b]8;;\u001b\\\r\nZZZZ\r\nnext"
                    .toByteArray(),
            )
            settle("next")
            assertEquals(listOf("1:#89"), emulator().hyperlinksForTesting())
            // And across separate writes while the tile is hidden, then revealed.
            present(pane(emptyList(), null))
            emulator().setPresentationActive(false)
            engine.writeOutput(
                "\u001b[4;1H\u001b]8;;https://x/90\u001b\\#90\u001b]8;;\u001b\\".toByteArray(),
            )
            engine.writeOutput("\r\n".toByteArray())
            engine.writeOutput("\r\nlater".toByteArray())
            emulator().setPresentationActive(true)
            settle("later")
            assertEquals(listOf("1:#90"), emulator().hyperlinksForTesting())
            // A link around blank cells is never confirmed and never lingers.
            engine.writeOutput(
                "\u001b]8;;https://x/blank\u001b\\   \u001b]8;;\u001b\\ end".toByteArray(),
            )
            settle("end")
            assertEquals(listOf("1:#90"), emulator().hyperlinksForTesting())
            // Several scrolls in one write push each line's own links into scrollback.
            engine.writeOutput("\r\n\r\n\r\nlast".toByteArray())
            settle("last")
            assertEquals(listOf("-2:#90"), emulator().hyperlinksForTesting())
            // A whole screen or more in one write is an erase without moverect: the link keeps only
            // its scrollback line, never the text now on its old row.
            present(pane(emptyList(), null))
            engine.writeOutput(
                "\u001b[4;1H\u001b]8;;https://x/91\u001b\\#91\u001b]8;;\u001b\\\r\n1\r\n2\r\n3\r\nabcd"
                    .toByteArray(),
            )
            settle("abcd")
            assertEquals(listOf("-1:#91"), emulator().hyperlinksForTesting())
            // So is one followed, in the same write, by a scroll that does report a move.
            present(pane(emptyList(), null))
            engine.writeOutput(
                ("\u001b[4;1H\u001b]8;;https://x/92\u001b\\#92\u001b]8;;\u001b\\" +
                        "\r\nx".repeat(5) +
                        "\u001b[1;3r\u001b[3;1H\nregion\u001b[r")
                    .toByteArray(),
            )
            settle("region")
            assertEquals(listOf("-3:#92"), emulator().hyperlinksForTesting())
            // A reverse index at the top, then a line feed at the bottom, in one write: the scrolls
            // don't merge, and the line feed's push to history comes after the reverse index's
            // move,
            // so each link is back on its row and the blank line pushed has none.
            present(pane(emptyList(), null))
            engine.writeOutput(
                ("\u001b[1;1H\u001b]8;;https://x/94\u001b\\#94\u001b]8;;\u001b\\" +
                        "\u001b[2;1H\u001b]8;;https://x/95\u001b\\#95\u001b]8;;\u001b\\")
                    .toByteArray(),
            )
            settle("#95")
            assertEquals(listOf("0:#94", "1:#95"), emulator().hyperlinksForTesting())
            engine.writeOutput("\u001b[1;1H\u001bM\u001b[4;1H\nsteady".toByteArray())
            settle("steady")
            assertEquals(listOf("0:#94", "1:#95"), emulator().hyperlinksForTesting())
            // A scroll up by the screen height or more sends every row, links and all, to history.
            engine.writeOutput("\u001b[9Sgone".toByteArray())
            settle("gone")
            assertEquals(listOf("-4:#94", "-3:#95"), emulator().hyperlinksForTesting())
            // A taller resize restores scrollback above the rows, again without moverect: a link
            // is dropped rather than left on the text now on its old row.
            present(pane(emptyList(), null))
            engine.writeOutput("old\r\n2\r\n3\r\n4\r\n5".toByteArray())
            engine.writeOutput(
                "\u001b[1;1H\u001b]8;;https://x/93\u001b\\#93\u001b]8;;\u001b\\".toByteArray(),
            )
            settle("#93")
            assertEquals(listOf("0:#93"), emulator().hyperlinksForTesting())
            emulator().resize(5, 30)
            settle("old")
            assertEquals(emptyList<String>(), emulator().hyperlinksForTesting())
        } finally {
            collector.cancel()
            engine.close()
        }
    }

    @Test
    fun actualNativeEngineResetsParserModesAndHonorsGenerationAndResourceOwnership() = runBlocking {
        val input = mutableListOf<ByteArray>()
        val engine = TermlibTerminalEngineFactory.create { input += it }
        fun pane(text: String) =
            PaneSnapshot(
                id = 7u,
                x = 0u,
                y = 0u,
                width = 30u,
                height = 4u,
                paused = false,
                seedRows = listOf(text.toByteArray()),
                deltas = byteArrayOf(),
            )
        fun flush() = shadowOf(Looper.getMainLooper()).idle()
        fun awaitText(text: String) {
            compose.waitUntil(2_000) { engine.visibleTextForTesting().contains(text) }
            assertTrue(engine.visibleTextForTesting().contains(text))
        }
        try {
            assertEquals("", engine.visibleTextForTesting())
            // A repeat (REP) before any character has nothing to repeat: it's ignored, not a hang.
            engine.install(pane("\u001b[bfirst\u001b[?1h\u001b[?2004h"))
            engine.emulator.value!!.setPresentationActive(true)
            awaitText("first")
            assertEquals("first", engine.visibleTextForTesting().lines().first().trimEnd())
            assertTrue(engine.useBracketedPaste)
            engine.dispatch(ExtraKey.UP)
            flush()
            assertArrayEquals("\u001bOA".toByteArray(), input.last())
            val first = engine.emulator.value!!
            engine.onEmulatorPresented(first)
            val next = engine.prepare(pane("second"))
            assertTrue(engine.publish(next))
            engine.emulator.value!!.setPresentationActive(true)
            awaitText("second")
            assertFalse(engine.visibleTextForTesting().contains("first"))
            assertFalse(
                "Presented old emulator must survive until the renderer releases it",
                first.isClosedForTesting,
            )
            // Unknown mode deliberately uses the safe bracketed policy, even
            // though the new native parser starts in default cursor mode.
            assertTrue(engine.useBracketedPaste)
            engine.dispatch(ExtraKey.UP)
            flush()
            assertArrayEquals("\u001b[A".toByteArray(), input.last())
            engine.activateWriteGeneration(1)
            engine.writeIfGeneration(1, "\u001b[?2004l".toByteArray())
            assertFalse(engine.useBracketedPaste)
            engine.onEmulatorDismissed(first)
            assertTrue(first.isClosedForTesting)
            engine.activateWriteGeneration(2)
            engine.writeIfGeneration(1, "wrong".toByteArray())
            assertFalse(engine.visibleTextForTesting().contains("wrong"))
            engine.writeIfGeneration(2, " good".toByteArray())
            engine.writeIfGeneration(2, " plain".toByteArray())
            awaitText("second good plain")
            engine.toggleModifier(TerminalModifier.CTRL, lock = false)
            assertTrue(engine.modifierLatch.value.active(TerminalModifier.CTRL))
            engine.dispatch(ExtraKey.MINUS)
            flush()
            assertFalse(engine.modifierLatch.value.active(TerminalModifier.CTRL))
            assertArrayEquals("\u001b[45;5u".toByteArray(), input.last())
            @Suppress("UNCHECKED_CAST")
            val abandoned =
                engine.prepare(pane("not published")) as TerminalOwnedBaseline<TerminalEmulator>
            assertFalse(abandoned.resource.isClosedForTesting)
            engine.discard(abandoned)
            assertTrue(
                "Discard must dispose the unpublished native resource",
                abandoned.resource.isClosedForTesting,
            )
            assertTrue(engine.visibleTextForTesting().contains("second good plain"))
            val current = engine.emulator.value!!
            engine.clear()
            assertNull(engine.emulator.value)
            assertEquals("", engine.visibleTextForTesting())
            assertTrue(
                "Clearing an unpresented native resource must dispose it",
                current.isClosedForTesting,
            )
            @Suppress("UNCHECKED_CAST")
            val late = engine.prepare(pane("late")) as TerminalOwnedBaseline<TerminalEmulator>
            assertFalse(late.resource.isClosedForTesting)
            engine.close()
            assertFalse(engine.publish(late))
            engine.close()
            assertTrue(
                "Rejected publication must dispose its native resource",
                late.resource.isClosedForTesting,
            )
            engine.dispatch(ExtraKey.TAB)
            engine.writeIfGeneration(2, "closed".toByteArray())
            assertEquals("", engine.visibleTextForTesting())
        } finally {
            engine.close()
        }
    }

    @Test
    fun nativeReplayRestoresCursorStyleForNeovimModeDetection() = runBlocking {
        val engine = TermlibTerminalEngineFactory.create {}
        fun pane(style: CursorStyle?, deltas: String = "") =
            PaneSnapshot(
                id = 7u,
                x = 0u,
                y = 0u,
                width = 30u,
                height = 4u,
                paused = false,
                seedRows = listOf("hello", "~", "~", " notes.txt").map(String::encodeToByteArray),
                deltas = deltas.encodeToByteArray(),
                cursor =
                    CursorState(
                        x = 5u,
                        y = 0u,
                        visible = true,
                        applicationCursor = false,
                        applicationKeypad = false,
                        style = style,
                    ),
            )
        suspend fun installAndRead(snapshot: PaneSnapshot): Pair<Int, ProgramInput> {
            engine.install(snapshot)
            val emulator = engine.emulator.value!!
            emulator.setPresentationActive(true)
            compose.waitUntil(2_000) { engine.visibleTextForTesting().contains("notes.txt") }
            val screen = emulator.screens().first()
            return screen.cursorStyle to Neovim.input(screen)
        }
        try {
            assertEquals(
                1 to ProgramInput.Generic,
                installAndRead(pane(CursorStyle.BLINKING_BLOCK)),
            )
            assertEquals(2 to ProgramInput.Keys, installAndRead(pane(CursorStyle.STEADY_BLOCK)))
            assertEquals(
                3 to ProgramInput.Keys,
                installAndRead(pane(CursorStyle.BLINKING_UNDERLINE)),
            )
            assertEquals(4 to ProgramInput.Keys, installAndRead(pane(CursorStyle.STEADY_UNDERLINE)))
            assertEquals(
                5 to ProgramInput.Line("hello"),
                installAndRead(pane(CursorStyle.BLINKING_BAR)),
            )
            assertEquals(
                6 to ProgramInput.Line("hello"),
                installAndRead(pane(CursorStyle.STEADY_BAR)),
            )
            assertEquals(1 to ProgramInput.Generic, installAndRead(pane(null)))
            // Post-capture DECSCUSR deltas override the seeded cursor style.
            assertEquals(
                6 to ProgramInput.Line("hello"),
                installAndRead(pane(CursorStyle.STEADY_BLOCK, deltas = "\u001b[6 q")),
            )
        } finally {
            engine.close()
        }
    }

    /**
     * Waits [millis] of real time on termlib's snapshot pacing. Pacing reads `System.nanoTime` and
     * runs each snapshot on upstream's `TerminalDispatcher`, a scheduled executor on real time that
     * neither the paused looper nor Compose's clock drives. Only a clock and a scheduler injected
     * into termlib's `TerminalEmulatorImpl` could drive it, a bigger patch than these waits
     * justify. A wait settles the runs already posted, spaces output across real beats, or gives a
     * window in which no snapshot may run.
     */
    private fun waitOnSnapshotPacing(millis: Long) {
        // ast-grep-ignore: kotlin-test-sleep -- termlib paces on System.nanoTime and its executor
        Thread.sleep(millis)
    }
}
