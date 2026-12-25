package com.tntmux.core.workspace

import com.tntmux.core.testing.FakeConnection
import com.tntmux.core.testing.TerminalFixture
import com.tntmux.core.testing.snapshot
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.TntmuxException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalControllerLifecycleTest {

    @Test
    fun `a stale recovery attempt after the controller goes live keeps its lease`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        fixture.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        fixture.runCurrent()
        // An attempt goes live, and then the workspace's worker runs one more, as it does for a
        // Retry it handles after the tile went live.
        fixture.recover(viewModel)
        fixture.runCurrent()
        val live = viewModel.state.value
        assertTrue(live is TerminalUiState.Live)
        val lease = fixture.service.connections.last()
        fixture.recover(viewModel)
        fixture.runCurrent()
        assertEquals(2, fixture.service.openCalls)
        assertEquals(0, lease.detaches)
        assertSame(live, viewModel.state.value)
        // The owner hears the controller is live, so the tile stops being pending.
        assertEquals(listOf(null, true, null, null), fixture.recoveryResults)
        assertEquals(PasteRequestResult.QUEUED, viewModel.paste("still live"))
        fixture.runCurrent()
        assertEquals("still live", lease.pastes.single().bytes.decodeToString())
        fixture.close(viewModel)
        assertEquals(1, lease.detaches)
    }

    @Test
    fun `stale generation drops callbacks and keyboard until fresh baseline`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.createShown()
        fixture.runCurrent()
        val oldListener = fixture.service.listeners.single()

        oldListener.onClosed(CloseReason.TRANSPORT_LOST)
        fixture.runCurrent()
        fixture.engine.keyboard("must-drop".encodeToByteArray())
        oldListener.onPaneDelta(7u, 6u, "late".encodeToByteArray())
        oldListener.onClosed(CloseReason.TRANSPORT_LOST)
        fixture.runCurrent()

        assertTrue(viewModel.state.value is TerminalUiState.Reconnecting)
        assertTrue(fixture.connection.inputs.isEmpty())
        assertTrue(fixture.engine.writes.isEmpty())
        assertEquals(1, fixture.engine.replaced.size)
        assertEquals(
            "the old generation's late close is no second failure",
            listOf(null, true),
            fixture.recoveryResults,
        )
    }

    @Test
    fun `dequeued old delta cannot commit after the frame becomes stale`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.createShown()
        fixture.runCurrent()
        val oldListener = fixture.service.listeners.single()
        val writeGate = CompletableDeferred<Unit>()
        fixture.engine.writeGates.add(writeGate)

        oldListener.onPaneDelta(7u, 6u, "must-not-commit".encodeToByteArray())
        fixture.runCurrent()
        assertTrue(fixture.engine.writeStarted.isCompleted)
        assertTrue(fixture.engine.writes.isEmpty())

        // A key whose send fails stales the frame while that write waits.
        fixture.connection.sendFailure = IllegalStateException("send failed")
        fixture.engine.keyboard("k".encodeToByteArray())
        fixture.runCurrent()
        assertTrue(viewModel.state.value is TerminalUiState.Reconnecting)
        writeGate.complete(Unit)
        fixture.runCurrent()

        assertTrue(fixture.engine.writes.isEmpty())
        assertEquals(1, fixture.engine.replaced.size)
    }

    @Test
    fun `offline reconnect failure retains stale frame blocks input and retry recovers`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.createShown()
        fixture.runCurrent()
        fixture.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        fixture.runCurrent()
        fixture.service.openFailures.add(TntmuxException.Connect(RetryClass.TRANSIENT))

        fixture.recover(viewModel)
        fixture.runCurrent()
        val failed = viewModel.state.value as TerminalUiState.Reconnecting
        assertFalse(failed.inFlight)
        assertEquals(
            "The host could not be reached. Tailscale must be on and signed in on this phone.",
            failed.errorMessage,
        )
        assertEquals(1, fixture.engine.replaced.size)
        fixture.engine.keyboard("blocked".encodeToByteArray())
        fixture.runCurrent()
        assertTrue(fixture.service.connections.flatMap { it.inputs }.isEmpty())

        viewModel.retry()
        fixture.runCurrent()
        assertTrue(viewModel.state.value is TerminalUiState.Live)
        assertEquals(3, fixture.service.openCalls)
        assertEquals(2, fixture.engine.replaced.size)
    }

    @Test
    fun `replacement close before snapshot retains stale frame and retry recovers`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.createShown()
        fixture.runCurrent()
        fixture.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        fixture.runCurrent()
        fixture.service.yieldAfterOpen = true
        fixture.service.onOpen = { listener, connection ->
            listener.onClosed(CloseReason.TRANSPORT_LOST)
            connection
        }

        fixture.recover(viewModel)
        fixture.runCurrent()

        val failed = viewModel.state.value as TerminalUiState.Reconnecting
        assertFalse(failed.inFlight)
        assertEquals(
            "The host connection was lost. Tailscale must be on and signed in on this phone.",
            failed.errorMessage,
        )
        assertEquals(1, fixture.engine.replaced.size)
        assertEquals(1, fixture.service.connections[1].detaches)

        fixture.service.yieldAfterOpen = false
        fixture.service.onOpen = null
        viewModel.retry()
        fixture.runCurrent()
        assertTrue(viewModel.state.value is TerminalUiState.Live)
        assertEquals(3, fixture.service.openCalls)
        assertEquals(2, fixture.engine.replaced.size)
    }

    @Test
    fun `snapshot failure detach callback cannot erase stale retry state`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.createShown()
        fixture.runCurrent()
        fixture.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        fixture.runCurrent()
        val replacement =
            FakeConnection(snapshot()).apply {
                snapshotGate = CompletableDeferred(Unit)
                snapshotFailure = IllegalStateException("snapshot failed")
            }
        fixture.service.connections.add(replacement)

        fixture.recover(viewModel)
        fixture.runCurrent()
        val beforeClose = viewModel.state.value as TerminalUiState.Reconnecting
        assertEquals("The terminal could not be attached.", beforeClose.errorMessage)
        assertEquals(1, replacement.detaches)
        fixture.service.listeners[1].onClosed(CloseReason.DETACHED)
        fixture.runCurrent()

        assertEquals(beforeClose, viewModel.state.value)
        assertEquals(1, fixture.engine.replaced.size)
        viewModel.retry()
        fixture.runCurrent()
        assertTrue(viewModel.state.value is TerminalUiState.Live)
        assertEquals(2, fixture.engine.replaced.size)
    }
}
