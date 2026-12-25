package com.tntmux.core.workspace

import com.tntmux.core.testing.FakeOutbound
import com.tntmux.core.testing.HOST_CHANGED
import com.tntmux.core.testing.TerminalFixture
import com.tntmux.core.testing.host
import com.tntmux.programs.Codex
import com.tntmux.programs.Vim
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalPasteTest {

    @Test
    fun `keys carry the quiet gap before Enter of the program in the pane they go to`() {
        // docs/program-plugins.md, "Where it plugs in": resolved for that pane as each key goes,
        // while programs are
        // recognized.
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        val pane = (viewModel.state.value as TerminalUiState.Live).paneId
        fun type(text: String) {
            fixture.engine.keyboard(text.encodeToByteArray())
            fixture.runCurrent()
        }
        type("a")
        val sequence = fixture.connection.snapshots.last().watermark + 1u
        fixture.service.listeners
            .single()
            .onPaneCommand(sequence, pane, PaneCommand("codex", false))
        fixture.runCurrent()
        type("\r")
        fixture.recognizesPrograms = false
        type("\r")
        assertEquals(listOf(0u, 200u, 0u), fixture.connection.enterGaps)
    }

    @Test
    fun `the keys pane is the live pane and its program what tmux says it runs`() {
        // What the tile's label and its keyboard read
        // (docs/program-plugins.md, "Detection, overrides, and the title bar").
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        assertNull("not live yet", viewModel.keysPane())
        fixture.runCurrent()
        val pane = (viewModel.state.value as TerminalUiState.Live).paneId
        assertEquals(pane, viewModel.keysPane())
        assertNull("before tmux says what it runs", viewModel.keysProgram())
        val sequence = fixture.connection.snapshots.last().watermark + 1u
        fixture.service.listeners
            .single()
            .onPaneCommand(sequence, pane, PaneCommand("codex", false))
        fixture.runCurrent()
        assertEquals(Codex, viewModel.keysProgram())
    }

    @Test
    fun `a tiles panes have only the plugins its controller was given`() {
        // The app's graph gives each controller its plugins (docs/program-plugins.md, "The
        // contract"): a program that none of them claims gets none.
        val fixture = TerminalFixture().apply { plugins = listOf(Vim) }
        val viewModel = fixture.create()
        fixture.runCurrent()
        val pane = (viewModel.state.value as TerminalUiState.Live).paneId
        val listener = fixture.service.listeners.single()
        val sequence = fixture.connection.snapshots.last().watermark
        listener.onPaneCommand(sequence + 1u, pane, PaneCommand("codex", false))
        fixture.runCurrent()
        assertNull(viewModel.keysProgram())
        listener.onPaneCommand(sequence + 2u, pane, PaneCommand("vim", false))
        fixture.runCurrent()
        assertSame(Vim, viewModel.keysProgram())
        fixture.close(viewModel)
    }

    @Test
    fun `the keyboards multi line text is a bracketed paste only while the program takes one`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        // On: a paste to send after the keyboard's keys, bracketed.
        val paste = viewModel.bracketedPaste("one\ntwo")
        assertNotNull(paste)
        assertEquals(PasteRequestResult.QUEUED, paste!!())
        fixture.runCurrent()
        val sent = (fixture.connection.outbound.single() as FakeOutbound.Paste).value
        assertArrayEquals("one\ntwo".encodeToByteArray(), sent.bytes)
        assertTrue(sent.bracketed)
        // Off: none, so the keyboard's lines go as keys.
        fixture.engine.useBracketedPaste = false
        assertNull(viewModel.bracketedPaste("one\ntwo"))
    }

    @Test
    fun `paste preserves utf8 boundaries mode and fifo ordering without Kotlin chunking`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()

        fixture.engine.keyboard("A".encodeToByteArray())
        fixture.engine.useBracketedPaste = false
        val first = "雪\u0000line\n🙂"
        assertEquals(PasteRequestResult.QUEUED, viewModel.paste(first))
        fixture.engine.keyboard("B".encodeToByteArray())
        fixture.engine.useBracketedPaste = true
        val second = "second"
        assertEquals(PasteRequestResult.QUEUED, viewModel.paste(second))
        fixture.runCurrent()

        assertEquals(4, fixture.connection.outbound.size)
        assertArrayEquals(
            "A".encodeToByteArray(),
            (fixture.connection.outbound[0] as FakeOutbound.Keys).bytes,
        )
        val firstPaste = (fixture.connection.outbound[1] as FakeOutbound.Paste).value
        assertArrayEquals(first.encodeToByteArray(), firstPaste.bytes)
        assertFalse(firstPaste.bracketed)
        assertArrayEquals(
            "B".encodeToByteArray(),
            (fixture.connection.outbound[2] as FakeOutbound.Keys).bytes,
        )
        val secondPaste = (fixture.connection.outbound[3] as FakeOutbound.Paste).value
        assertArrayEquals(second.encodeToByteArray(), secondPaste.bytes)
        assertTrue(secondPaste.bracketed)
        assertEquals(7uL, firstPaste.paneId)
        assertEquals(7uL, secondPaste.paneId)
    }

    @Test
    fun `large paste stays one item and oversize or saturation is non terminal`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        val payload128 = "雪🙂abc".repeat(13_107) + "XY"
        assertEquals(128 * 1024, payload128.encodeToByteArray().size)

        assertEquals(PasteRequestResult.QUEUED, viewModel.paste(payload128))
        fixture.runCurrent()
        assertEquals(1, fixture.connection.pastes.size)
        assertArrayEquals(payload128.encodeToByteArray(), fixture.connection.pastes.single().bytes)

        val maximumFixture = TerminalFixture()
        val maximumModel = maximumFixture.create()
        maximumFixture.runCurrent()
        val maximum = "x".repeat(PASTE_BYTE_CAPACITY)
        assertEquals(PasteRequestResult.QUEUED, maximumModel.paste(maximum))
        maximumFixture.runCurrent()
        assertEquals(PASTE_BYTE_CAPACITY, maximumFixture.connection.pastes.single().bytes.size)
        assertEquals(
            PasteRequestResult.TOO_LARGE,
            maximumModel.paste("x".repeat(PASTE_BYTE_CAPACITY + 1)),
        )
        assertTrue(maximumModel.state.value is TerminalUiState.Live)

        val busyFixture = TerminalFixture()
        val busyModel = busyFixture.create()
        busyFixture.runCurrent()
        busyFixture.connection.sendGate = CompletableDeferred()
        assertEquals(
            PasteRequestResult.QUEUED,
            busyModel.paste("y".repeat(PASTE_BYTE_CAPACITY)),
        )
        busyFixture.runCurrent()
        assertTrue(busyFixture.connection.sendStarted.isCompleted)
        busyFixture.engine.keyboard("K".encodeToByteArray())
        busyFixture.runCurrent()
        assertEquals(
            PasteRequestResult.BUSY,
            busyModel.paste("second paste must not fit"),
        )
        assertTrue(busyModel.state.value is TerminalUiState.Live)
        assertEquals(0, busyFixture.connection.detaches)
        assertEquals(PASTE_BYTE_CAPACITY + 1, busyModel.retainedInputBytesForTesting)
        busyFixture.connection.sendGate?.complete(Unit)
        busyFixture.runCurrent()
        assertEquals(2, busyFixture.connection.outbound.size)
        assertEquals(
            PASTE_BYTE_CAPACITY,
            (busyFixture.connection.outbound[0] as FakeOutbound.Paste).value.bytes.size,
        )
        assertArrayEquals(
            "K".encodeToByteArray(),
            (busyFixture.connection.outbound[1] as FakeOutbound.Keys).bytes,
        )
        assertEquals(0, busyModel.retainedInputBytesForTesting)
    }

    @Test
    fun `generation clear retains only in flight paste accounting until release`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        fixture.connection.sendGate = CompletableDeferred()
        assertEquals(
            PasteRequestResult.QUEUED,
            viewModel.paste("p".repeat(PASTE_BYTE_CAPACITY)),
        )
        fixture.runCurrent()
        fixture.engine.keyboard("queued-old-key".encodeToByteArray())
        assertEquals(
            PASTE_BYTE_CAPACITY + "queued-old-key".length,
            viewModel.retainedInputBytesForTesting,
        )

        viewModel.updateHost(host().copy(address = "paste-replacement"))
        fixture.runCurrent()
        assertEquals(PASTE_BYTE_CAPACITY, viewModel.retainedInputBytesForTesting)
        fixture.connection.sendGate?.complete(Unit)
        fixture.runCurrent()

        assertEquals(0, viewModel.retainedInputBytesForTesting)
        assertEquals(
            fixture.stale(HOST_CHANGED, retry = null).copy(waitsForChoice = true),
            viewModel.state.value,
        )
        assertEquals(1, fixture.connection.pastes.size)
        assertTrue(fixture.connection.inputs.isEmpty())
    }

    @Test
    fun `paste waits for shown live output and a failed send replaces the connection`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.createShown()
        fixture.runCurrent()
        assertEquals(PasteRequestResult.NO_TEXT, viewModel.paste(null))
        assertEquals(PasteRequestResult.NO_TEXT, viewModel.paste(""))

        viewModel.setPresentationForeground(false)
        assertEquals(PasteRequestResult.NOT_LIVE, viewModel.paste("must-not-send"))
        var clipboardRead = false
        assertEquals(
            PasteRequestResult.NOT_LIVE,
            viewModel.pasteFromClipboard {
                clipboardRead = true
                "must-not-read"
            },
        )
        assertFalse(clipboardRead)
        fixture.runCurrent()
        assertTrue(fixture.connection.pastes.isEmpty())

        viewModel.setPresentationForeground(true)
        fixture.runCurrent()
        // Backgrounding keeps the connection.
        assertEquals(1, fixture.service.openCalls)
        val active = fixture.connection
        active.pasteFailure = IllegalStateException("paste failed")
        assertEquals(PasteRequestResult.QUEUED, viewModel.paste("fails"))
        fixture.runCurrent()

        assertEquals(
            "Terminal input could not be sent.",
            (viewModel.state.value as TerminalUiState.Reconnecting).errorMessage,
        )
        assertEquals(1, active.detaches)
        assertTrue(active.pastes.isEmpty())
    }
}
