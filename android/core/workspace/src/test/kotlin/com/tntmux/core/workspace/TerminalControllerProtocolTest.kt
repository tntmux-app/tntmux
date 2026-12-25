package com.tntmux.core.workspace

import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.testing.ATTACH_CAPTURES
import com.tntmux.core.testing.CONNECTION_LOST
import com.tntmux.core.testing.TerminalFixture
import com.tntmux.core.testing.UNREACHABLE
import com.tntmux.core.testing.firstContact
import com.tntmux.core.testing.snapshot
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.StructureEvent
import com.tntmux.ffi.StructureKind
import com.tntmux.ffi.TntmuxException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalControllerProtocolTest {

    @Test
    fun `callback before snapshot applies only newer ordered bytes`() {
        val fixture = TerminalFixture()
        fixture.service.onOpen = { listener, connection ->
            listener.onPaneDelta(7u, 6u, "after".encodeToByteArray())
            connection
        }
        val viewModel = fixture.create()
        fixture.runCurrent()

        assertEquals(TerminalUiState.Live("remote", 7u, false), viewModel.state.value)
        assertEquals(
            "an in-order pre-snapshot delta must not trigger another snapshot",
            ATTACH_CAPTURES,
            fixture.connection.snapshotCalls,
        )
        assertEquals(1, fixture.engine.replaced.size)
        assertEquals("seed", fixture.engine.replaced.single().seedRows.single().decodeToString())
        assertEquals(listOf("after"), fixture.engine.writes.map(ByteArray::decodeToString))
        assertEquals(listOf(2u), fixture.connection.flowControl)
    }

    @Test
    fun `watermark drops stale and gap forces one fresh snapshot`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        fixture.connection.snapshots.clear()
        fixture.connection.snapshots.add(snapshot(watermark = 9u, seed = "fresh"))
        val listener = fixture.service.listeners.single()

        listener.onPaneDelta(7u, 5u, "stale".encodeToByteArray())
        listener.onPaneDelta(7u, 8u, "gap".encodeToByteArray())
        fixture.runCurrent()

        assertEquals(ATTACH_CAPTURES + 1, fixture.connection.snapshotCalls)
        assertEquals("fresh", fixture.engine.replaced.last().seedRows.single().decodeToString())
        assertTrue(fixture.engine.writes.isEmpty())
        assertTrue(viewModel.state.value is TerminalUiState.Live)
    }

    @Test
    fun `resync storm and structure change never call ffi from callback`() {
        val fixture = TerminalFixture()
        fixture.attachShowsOpenedScreen()
        fixture.connection.snapshots.add(snapshot(watermark = 6u, seed = "resync-one"))
        fixture.connection.snapshots.add(snapshot(watermark = 7u, seed = "resync-two"))
        fixture.create()
        fixture.runCurrent()
        val listener = fixture.service.listeners.single()

        listener.onResyncRequired()
        listener.onResyncRequired()
        listener.onStructure(
            7u,
            StructureEvent(StructureKind.LAYOUT_CHANGE, null, 2u, null, null, "layout"),
        )
        assertEquals(ATTACH_CAPTURES, fixture.connection.snapshotCalls)
        fixture.runCurrent()

        assertTrue(fixture.connection.snapshotCalls in ATTACH_CAPTURES + 1..ATTACH_CAPTURES + 2)
        assertFalse(fixture.connection.calledFromCallback)
    }

    @Test
    fun `keyboard bytes stay byte exact and extra keys stay in termlib engine`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        val arbitrary = byteArrayOf(0, 3, 27, -1)

        fixture.engine.keyboard(arbitrary)
        viewModel.toggleModifier(TerminalModifier.CTRL, lock = false)
        viewModel.pressExtraKey(ExtraKey.MINUS)
        viewModel.pressExtraKey(ExtraKey.UP)
        fixture.runCurrent()

        assertArrayEquals(arbitrary, fixture.connection.inputs.single().second)
        assertEquals(listOf(ExtraKey.MINUS, ExtraKey.UP), fixture.engine.dispatched)
        assertTrue(fixture.engine.modifierLatch.value.active(TerminalModifier.CTRL))
    }

    @Test
    fun `keys queued for a pane that a reinstall unfocuses are dropped`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        fixture.connection.sendGate = CompletableDeferred()
        fixture.engine.keyboard("a".encodeToByteArray())
        fixture.runCurrent()
        fixture.engine.keyboard("b".encodeToByteArray())
        // Pane 7 exits while "a" is in flight. The next screen shows only pane 9, so the reinstall
        // focuses it.
        val next = snapshot(watermark = 6u)
        fixture.connection.snapshots.clear()
        fixture.connection.snapshots.add(
            next.copy(
                windows =
                    next.windows.map { window ->
                        window.copy(panes = window.panes.map { it.copy(id = 9u) })
                    },
            ),
        )
        fixture.service.listeners.single().onResyncRequired()
        fixture.runCurrent()
        assertEquals(9uL, (viewModel.state.value as TerminalUiState.Live).paneId)
        // The reinstall kept both keys: "a" in flight and "b" queued.
        assertEquals(2, viewModel.retainedInputBytesForTesting)
        fixture.connection.sendGate!!.complete(Unit)
        fixture.runCurrent()

        assertEquals(
            listOf(7uL to "a"),
            fixture.connection.inputs.map { (pane, bytes) -> pane to bytes.decodeToString() },
        )
        assertEquals(0, viewModel.retainedInputBytesForTesting)
        assertTrue(viewModel.state.value is TerminalUiState.Live)
        fixture.close(viewModel)
    }

    @Test
    fun `unknown cancel never writes and accept retries through a fresh open`() {
        val fixture = TerminalFixture()
        val contact = firstContact()
        fixture.service.openFailures.add(
            TntmuxException.HostKeyUnknown(contact, RetryClass.NEEDS_USER),
        )
        val viewModel = fixture.create()
        fixture.runCurrent()
        assertEquals(TerminalUiState.TrustPrompt(contact), viewModel.state.value)

        viewModel.cancelHostKey()
        fixture.runCurrent()
        assertEquals(0, fixture.service.accepted.size)
        assertTrue(viewModel.state.value is TerminalUiState.Failed)

        viewModel.retry()
        fixture.runCurrent()
        assertTrue(viewModel.state.value is TerminalUiState.Live)

        val acceptFixture = TerminalFixture()
        acceptFixture.service.openFailures.add(
            TntmuxException.HostKeyUnknown(contact, RetryClass.NEEDS_USER),
        )
        val accepting = acceptFixture.create()
        acceptFixture.runCurrent()
        accepting.acceptHostKey()
        acceptFixture.runCurrent()
        assertEquals(listOf(contact), acceptFixture.service.accepted)
        assertEquals(2, acceptFixture.service.openCalls)
        assertTrue(accepting.state.value is TerminalUiState.Live)
    }

    @Test
    fun `algorithm warning mismatch and revoked remain distinct hard failures`() {
        val warning = TerminalFixture()
        val contact = firstContact(otherAlgorithms = listOf("ssh-rsa"))
        warning.service.openFailures.add(
            TntmuxException.HostKeyUnknown(contact, RetryClass.NEEDS_USER),
        )
        val warningModel = warning.create()
        warning.runCurrent()
        assertTrue(
            (warningModel.state.value as TerminalUiState.TrustPrompt)
                .dialogState
                .isAlgorithmWarning,
        )

        val mismatch = TerminalFixture()
        mismatch.service.openFailures.add(
            TntmuxException.HostKeyMismatch(
                host = "host",
                port = 2222u,
                algorithm = "ssh-ed25519",
                expected = listOf("SHA256:old"),
                got = "SHA256:new",
                RetryClass.NEEDS_USER,
            ),
        )
        val mismatchModel = mismatch.create()
        mismatch.runCurrent()
        val mismatchState = mismatchModel.state.value as TerminalUiState.HardFail
        assertFalse(mismatchState.revoked)
        assertEquals(listOf("SHA256:old"), mismatchState.expected)

        val revoked = TerminalFixture()
        revoked.service.openFailures.add(
            TntmuxException.HostKeyRevoked(
                "host",
                22u,
                "ssh-ed25519",
                "SHA256:bad",
                RetryClass.NEEDS_USER,
            ),
        )
        val revokedModel = revoked.create()
        revoked.runCurrent()
        assertTrue((revokedModel.state.value as TerminalUiState.HardFail).revoked)
    }

    @Test
    fun `route close detaches exactly once while remote close does not double detach`() {
        val live = TerminalFixture()
        val liveModel = live.create()
        live.runCurrent()
        liveModel.closeRoute()
        liveModel.closeRoute()
        live.runCurrent()
        assertEquals(1, live.connection.detaches)

        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        fixture.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        fixture.runCurrent()
        assertEquals(fixture.stale(CONNECTION_LOST), viewModel.state.value)

        viewModel.closeRoute()
        viewModel.closeRoute()
        fixture.runCurrent()
        assertEquals(1, fixture.connection.detaches)
    }

    @Test
    fun `old connection callbacks and queued input cannot cross a generation`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        val old = fixture.connection
        val oldListener = fixture.service.listeners.single()
        // One key's send waits, and another queues behind it.
        old.sendGate = CompletableDeferred()
        fixture.engine.keyboard("sent".encodeToByteArray())
        fixture.runCurrent()
        assertTrue(old.sendStarted.isCompleted)
        fixture.engine.keyboard("stale-input".encodeToByteArray())

        // A lost transport, and recovery's replacement.
        oldListener.onClosed(CloseReason.TRANSPORT_LOST)
        fixture.runCurrent()
        fixture.recover(viewModel)
        fixture.runCurrent()
        assertTrue(viewModel.state.value is TerminalUiState.Live)
        old.sendGate?.complete(Unit)
        oldListener.onPaneDelta(7u, 6u, "stale-output".encodeToByteArray())
        fixture.runCurrent()

        assertTrue(fixture.service.connections.last().inputs.isEmpty())
        assertTrue(fixture.engine.writes.isEmpty())
        assertEquals(1, old.detaches)
        assertEquals(2, fixture.service.openCalls)
    }

    @Test
    fun `global sequence advances across other panes and rejects duplicates`() {
        val fixture = TerminalFixture()
        fixture.create()
        fixture.runCurrent()
        val listener = fixture.service.listeners.single()

        listener.onPaneDelta(99u, 6u, "other-pane".encodeToByteArray())
        listener.onPaneDelta(7u, 7u, "selected".encodeToByteArray())
        listener.onPaneDelta(7u, 7u, "duplicate".encodeToByteArray())
        listener.onPaneDelta(7u, 4u, "stale".encodeToByteArray())
        fixture.runCurrent()

        assertEquals(listOf("selected"), fixture.engine.writes.map(ByteArray::decodeToString))
        assertEquals(ATTACH_CAPTURES, fixture.connection.snapshotCalls)
    }

    @Test
    fun `empty server snapshot fails closed and releases its connection`() {
        val fixture = TerminalFixture()
        fixture.connection.snapshots.clear()
        fixture.connection.snapshots.add(snapshot().copy(windows = emptyList()))
        val viewModel = fixture.create()
        fixture.runCurrent()

        assertTrue(viewModel.state.value is TerminalUiState.Failed)
        assertEquals(1, fixture.connection.detaches)
        assertTrue(fixture.engine.replaced.isEmpty())
    }

    @Test
    fun `remote close invalidates later callback events and releases once`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        val listener = fixture.service.listeners.single()

        listener.onPaneDelta(7u, 6u, "before-close".encodeToByteArray())
        listener.onClosed(CloseReason.REMOTE_EXIT)
        listener.onPaneDelta(7u, 7u, "after-close".encodeToByteArray())
        fixture.runCurrent()

        assertEquals(listOf("before-close"), fixture.engine.writes.map(ByteArray::decodeToString))
        val closed = viewModel.state.value as TerminalUiState.Closed
        assertEquals(CloseReason.REMOTE_EXIT, closed.reason)
        assertEquals(7uL, closed.stale?.live?.paneId)
        assertNotNull(viewModel.frame.value)
        assertEquals(1, fixture.connection.detaches)
    }

    @Test
    fun `pin store failure does not retry or turn into a trusted connection`() {
        val fixture = TerminalFixture()
        fixture.service.openFailures.add(
            TntmuxException.HostKeyUnknown(firstContact(), RetryClass.NEEDS_USER),
        )
        fixture.service.acceptFailure = IllegalStateException("disk full")
        val viewModel = fixture.create()
        fixture.runCurrent()

        viewModel.acceptHostKey()
        fixture.runCurrent()

        assertTrue(viewModel.state.value is TerminalUiState.Failed)
        assertEquals(1, fixture.service.openCalls)
        assertTrue(fixture.service.accepted.isEmpty())
    }

    @Test
    fun `paused pane continue uses the selected pane only`() {
        val fixture = TerminalFixture()
        fixture.connection.snapshots.clear()
        fixture.connection.snapshots.add(snapshot(paused = true))
        val viewModel = fixture.create()
        fixture.runCurrent()

        assertTrue((viewModel.state.value as TerminalUiState.Live).paused)
        viewModel.continuePane()
        fixture.runCurrent()
        assertEquals(listOf(7uL), fixture.connection.continues)
    }

    @Test
    fun `byte bounded callback flood overflows to one fresh baseline`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        val listener = fixture.service.listeners.single()
        fixture.connection.snapshots.add(snapshot(watermark = 400u, seed = "bounded-fresh"))
        val chunk = ByteArray(32 * 1024) { 'x'.code.toByte() }

        repeat(300) { index ->
            listener.onPaneDelta(7u, (index + 6).toULong(), chunk)
        }

        assertTrue(viewModel.retainedInboundBytesForTesting <= EVENT_BYTE_CAPACITY)
        fixture.runCurrent()
        assertTrue(fixture.connection.snapshotCalls >= 2)
        assertEquals(
            "bounded-fresh",
            fixture.engine.replaced.last().seedRows.single().decodeToString(),
        )
        assertTrue(viewModel.state.value is TerminalUiState.Live)
    }

    @Test
    fun `two pre snapshot overflows require a baseline newer than both floods`() {
        val fixture = TerminalFixture()
        fixture.connection.snapshots.add(snapshot(watermark = 600u, seed = "after-first-overflow"))
        fixture.connection.snapshots.add(
            snapshot(watermark = 1_200u, seed = "after-second-overflow"),
        )
        val firstSnapshot = CompletableDeferred<Unit>()
        val secondSnapshot = CompletableDeferred<Unit>()
        fixture.connection.snapshotGates.add(firstSnapshot)
        fixture.connection.snapshotGates.add(secondSnapshot)
        fixture.attachShowsOpenedScreen()
        val viewModel = fixture.create()
        fixture.runCurrent()
        val listener = fixture.service.listeners.single()
        val chunk = ByteArray(32 * 1024) { 'x'.code.toByte() }

        repeat(300) { index ->
            listener.onPaneDelta(7u, (index + 6).toULong(), chunk)
        }
        assertTrue(viewModel.retainedInboundBytesForTesting <= EVENT_BYTE_CAPACITY)
        firstSnapshot.complete(Unit)
        fixture.runCurrent()
        assertEquals(ATTACH_CAPTURES + 1, fixture.connection.snapshotCalls)

        repeat(300) { index ->
            listener.onPaneDelta(7u, (index + 606).toULong(), chunk)
        }
        assertTrue(viewModel.retainedInboundBytesForTesting <= EVENT_BYTE_CAPACITY)
        secondSnapshot.complete(Unit)
        fixture.scope.advanceUntilIdle()

        assertEquals(ATTACH_CAPTURES + 2, fixture.connection.snapshotCalls)
        assertEquals(
            "after-second-overflow",
            fixture.engine.replaced.last().seedRows.single().decodeToString(),
        )
        assertTrue(viewModel.state.value is TerminalUiState.Live)
    }

    @Test
    fun `live callbacks cannot overtake gated replay onto a newer baseline`() {
        val fixture = TerminalFixture()
        fixture.service.openGate = CompletableDeferred()
        val writeGate = CompletableDeferred<Unit>()
        fixture.engine.writeGates.add(writeGate)
        val viewModel = fixture.create()
        fixture.runCurrent()
        val listener = fixture.service.listeners.single()

        listener.onPaneDelta(7u, 6u, "six".encodeToByteArray())
        listener.onPaneDelta(7u, 7u, "seven".encodeToByteArray())
        fixture.runCurrent()
        fixture.service.openGate?.complete(Unit)
        fixture.runCurrent()
        assertTrue(fixture.engine.writeStarted.isCompleted)
        assertFalse(viewModel.state.value is TerminalUiState.Live)
        // What a resync would fetch now: none should.
        fixture.connection.snapshots.clear()
        fixture.connection.snapshots.add(snapshot(watermark = 8u, seed = "unnecessary-resync"))

        listener.onPaneDelta(7u, 8u, "eight".encodeToByteArray())
        fixture.runCurrent()
        assertEquals(ATTACH_CAPTURES, fixture.connection.snapshotCalls)
        writeGate.complete(Unit)
        fixture.runCurrent()

        assertEquals(ATTACH_CAPTURES, fixture.connection.snapshotCalls)
        assertEquals(
            listOf("six", "seven", "eight"),
            fixture.engine.writes.map(ByteArray::decodeToString),
        )
        assertTrue(viewModel.state.value is TerminalUiState.Live)
    }

    @Test
    fun `stale prepared snapshot is discarded after replacement attach fails`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        fixture.connection.snapshots.clear()
        fixture.connection.snapshots.add(snapshot(watermark = 6u, seed = "stale-prepared"))
        val prepareGate = CompletableDeferred<Unit>()
        fixture.engine.prepareGates.add(prepareGate)

        fixture.service.listeners.single().onResyncRequired()
        fixture.runCurrent()
        assertTrue(fixture.engine.prepareStarted.isCompleted)
        // While that resnapshot prepares, a key whose send fails drops the connection, and
        // recovery's replacement fails.
        fixture.connection.sendFailure = IllegalStateException("send failed")
        fixture.engine.keyboard("k".encodeToByteArray())
        fixture.runCurrent()
        fixture.service.openFailures.add(TntmuxException.Connect(RetryClass.TRANSIENT))
        fixture.recover(viewModel)
        fixture.runCurrent()
        val failed = fixture.stale(UNREACHABLE)
        assertEquals(failed, viewModel.state.value)

        prepareGate.complete(Unit)
        fixture.runCurrent()

        assertEquals(failed, viewModel.state.value)
        assertEquals(
            listOf("seed"),
            fixture.engine.replaced.map { it.seedRows.single().decodeToString() },
        )
        assertEquals(
            listOf("stale-prepared"),
            fixture.engine.discarded.map { it.seedRows.single().decodeToString() },
        )
    }

    @Test
    fun `input memory bound includes blocked send and rejects oversized item`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        fixture.connection.sendGate = CompletableDeferred()
        val maximumItem = ByteArray(INPUT_ITEM_BYTE_CAPACITY) { 'i'.code.toByte() }

        fixture.engine.keyboard(maximumItem)
        fixture.runCurrent()
        assertTrue(fixture.connection.sendStarted.isCompleted)
        repeat(INPUT_BYTE_CAPACITY / INPUT_ITEM_BYTE_CAPACITY - 1) {
            fixture.engine.keyboard(maximumItem)
        }
        assertEquals(INPUT_BYTE_CAPACITY, viewModel.retainedInputBytesForTesting)
        fixture.engine.keyboard(maximumItem)

        assertEquals(
            fixture.stale("Terminal input queue is full.", retry = null),
            viewModel.state.value,
        )
        fixture.runCurrent()
        assertEquals(1, fixture.connection.detaches)
        assertEquals(INPUT_ITEM_BYTE_CAPACITY, viewModel.retainedInputBytesForTesting)
        fixture.connection.sendGate?.complete(Unit)
        fixture.runCurrent()
        assertEquals(0, viewModel.retainedInputBytesForTesting)
        assertEquals(1, fixture.connection.inputs.size)

        val oversizedFixture = TerminalFixture()
        val oversizedModel = oversizedFixture.create()
        oversizedFixture.runCurrent()
        oversizedFixture.engine.keyboard(ByteArray(INPUT_ITEM_BYTE_CAPACITY + 1))

        assertEquals(
            oversizedFixture.stale("Terminal input queue is full.", retry = null),
            oversizedModel.state.value,
        )
        oversizedFixture.runCurrent()
        assertEquals(1, oversizedFixture.connection.detaches)
        assertTrue(oversizedFixture.connection.inputs.isEmpty())
        assertEquals(0, oversizedModel.retainedInputBytesForTesting)
    }

    @Test
    fun `thousands of adjacent native input callbacks coalesce behind a blocked send`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        fixture.connection.sendGate = CompletableDeferred()

        repeat(4 * 1024) { fixture.engine.keyboard(byteArrayOf('x'.code.toByte())) }
        fixture.runCurrent()

        assertTrue(viewModel.state.value is TerminalUiState.Live)
        assertEquals(4 * 1024, viewModel.retainedInputBytesForTesting)
        assertEquals(0, fixture.connection.detaches)
        fixture.connection.sendGate?.complete(Unit)
        fixture.runCurrent()
        assertEquals(0, viewModel.retainedInputBytesForTesting)
        assertEquals(
            "x".repeat(4 * 1024),
            fixture.connection.inputs.joinToString("") { it.second.decodeToString() },
        )
    }

    @Test
    fun `stale generation flood cannot evict current close`() {
        val fixture = TerminalFixture()
        val viewModel = fixture.create()
        fixture.runCurrent()
        val staleListener = fixture.service.listeners.single()

        // A lost transport, and recovery's replacement.
        staleListener.onClosed(CloseReason.TRANSPORT_LOST)
        fixture.runCurrent()
        fixture.recover(viewModel)
        fixture.runCurrent()
        val currentListener = fixture.service.listeners.last()
        currentListener.onClosed(CloseReason.TRANSPORT_LOST)
        repeat(300) { index ->
            staleListener.onPaneDelta(
                paneId = 7u,
                sequence = (index + 6).toULong(),
                bytes = ByteArray(32 * 1024) { 's'.code.toByte() },
            )
        }
        fixture.runCurrent()

        assertEquals(fixture.stale(CONNECTION_LOST), viewModel.state.value)
        assertEquals(1, fixture.service.connections.last().detaches)
        assertEquals(0, viewModel.retainedInboundBytesForTesting)
    }

    @Test
    fun `cancellation resistant open success after route close detaches exactly once`() {
        val fixture = TerminalFixture()
        fixture.service.openGate = CompletableDeferred()
        val viewModel = fixture.create()
        fixture.runCurrent()
        assertTrue(fixture.service.openStarted.isCompleted)

        viewModel.closeRoute()
        fixture.service.openGate?.complete(Unit)
        fixture.runCurrent()

        assertEquals(1, fixture.connection.detaches)
        assertFalse(viewModel.state.value is TerminalUiState.Live)
    }

    @Test
    fun `in flight old generation failures cannot overwrite a replacement`() {
        val inputFixture = TerminalFixture()
        val inputModel = inputFixture.create()
        inputFixture.runCurrent()
        inputFixture.connection.sendGate = CompletableDeferred()
        inputFixture.connection.sendFailure = IllegalStateException("late input failure")
        inputFixture.engine.keyboard("old".encodeToByteArray())
        inputFixture.runCurrent()
        assertTrue(inputFixture.connection.sendStarted.isCompleted)
        // Each old operation waits while a lost transport or a failed send drops its connection,
        // and recovery replaces it.
        inputFixture.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        inputFixture.runCurrent()
        inputFixture.recover(inputModel)
        inputFixture.runCurrent()
        inputFixture.connection.sendGate?.complete(Unit)
        inputFixture.runCurrent()
        assertTrue(inputModel.state.value is TerminalUiState.Live)

        val continueFixture = TerminalFixture()
        continueFixture.connection.snapshots.clear()
        continueFixture.connection.snapshots.add(snapshot(paused = true))
        val continueModel = continueFixture.create()
        continueFixture.runCurrent()
        continueFixture.connection.continueGate = CompletableDeferred()
        continueFixture.connection.continueFailure = IllegalStateException("late continue failure")
        continueModel.continuePane()
        continueFixture.runCurrent()
        assertTrue(continueFixture.connection.continueStarted.isCompleted)
        continueFixture.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        continueFixture.runCurrent()
        continueFixture.recover(continueModel)
        continueFixture.runCurrent()
        continueFixture.connection.continueGate?.complete(Unit)
        continueFixture.runCurrent()
        assertTrue(continueModel.state.value is TerminalUiState.Live)

        val snapshotFixture = TerminalFixture()
        val snapshotModel = snapshotFixture.create()
        snapshotFixture.runCurrent()
        snapshotFixture.connection.snapshotGate = CompletableDeferred()
        snapshotFixture.connection.snapshotFailure = IllegalStateException("late snapshot failure")
        snapshotFixture.service.listeners.single().onResyncRequired()
        snapshotFixture.runCurrent()
        assertTrue(snapshotFixture.connection.snapshotStarted.isCompleted)
        snapshotFixture.connection.sendFailure = IllegalStateException("send failed")
        snapshotFixture.engine.keyboard("k".encodeToByteArray())
        snapshotFixture.runCurrent()
        snapshotFixture.recover(snapshotModel)
        snapshotFixture.runCurrent()
        snapshotFixture.connection.snapshotGate?.complete(Unit)
        snapshotFixture.runCurrent()
        assertTrue(snapshotModel.state.value is TerminalUiState.Live)
    }
}
