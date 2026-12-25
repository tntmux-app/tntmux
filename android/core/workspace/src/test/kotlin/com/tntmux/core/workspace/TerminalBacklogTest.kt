package com.tntmux.core.workspace

import com.tntmux.core.testing.FakeConnection
import com.tntmux.core.testing.TerminalFixture
import com.tntmux.core.testing.snapshot
import com.tntmux.ffi.CloseReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A tile behind on its output skips ahead to fresh captures at a bounded rate. */
@OptIn(ExperimentalCoroutinesApi::class)
class TerminalBacklogTest {
    private val f = TerminalFixture()
    private val scheduler = f.scope.testScheduler
    private val half = ByteArray(EVENT_BYTE_CAPACITY / 2 + 1)

    /** Two chunks that overflow the inbound bound. */
    private fun overflow(listener: TerminalListener, sequence: ULong) {
        listener.onPaneDelta(7u, sequence, half)
        listener.onPaneDelta(7u, sequence + 1u, half)
        scheduler.runCurrent()
    }

    private fun written(text: String) = f.engine.writes.any { it.decodeToString() == text }

    private fun seed() = f.engine.replaced.last().seedRows.single().decodeToString()

    /** Keeps the attach on the opened screen, and queues the screens that later reseeds fetch. */
    private fun reseeds(vararg watermarks: Pair<Int, String>) {
        f.attachShowsOpenedScreen()
        for ((watermark, seed) in watermarks) f.connection.snapshots.add(
            snapshot(watermark.toULong(), seed),
        )
    }

    @Test
    fun aBacklogReseedsAtOnceThenAtMostOncePerIntervalSkippingOutputMeanwhile() {
        reseeds(100 to "first", 200 to "second", 300 to "third", 400 to "fourth", 500 to "fifth")
        val vm = f.create()
        f.runCurrent()
        val listener = f.service.listeners.single()
        val calls = f.connection.snapshotCalls

        overflow(listener, 6u)
        assertEquals("a first backlog reseeds at once", calls + 1, f.connection.snapshotCalls)
        assertEquals("first", seed())
        assertEquals("a reseed alone pauses nothing", 0, f.connection.skips)

        overflow(listener, 101u)
        assertEquals("a second within the interval waits", calls + 1, f.connection.snapshotCalls)
        assertEquals("and tmux pauses the output it skips", 1, f.connection.skips)
        // The overflow dropped 101 and 102: the gap waits for that reseed too.
        listener.onPaneDelta(7u, 103u, "skipped".encodeToByteArray())
        scheduler.runCurrent()
        assertFalse("output the deferred reseed replaces is not parsed", written("skipped"))
        assertEquals(calls + 1, f.connection.snapshotCalls)
        scheduler.advanceTimeBy(1_000)
        scheduler.runCurrent()
        assertEquals(calls + 2, f.connection.snapshotCalls)
        assertEquals("second", seed())
        assertEquals("once per skipped interval", 1, f.connection.skips)
        listener.onPaneDelta(7u, 201u, "parsed".encodeToByteArray())
        scheduler.runCurrent()
        assertTrue("after it, output is parsed again", written("parsed"))

        // The flood outlasted one interval, so the next is two seconds.
        scheduler.advanceTimeBy(1_500)
        scheduler.runCurrent()
        overflow(listener, 202u)
        assertEquals("still inside the doubled interval", calls + 2, f.connection.snapshotCalls)
        scheduler.advanceTimeBy(500)
        scheduler.runCurrent()
        assertEquals(calls + 3, f.connection.snapshotCalls)
        assertEquals("third", seed())
        assertEquals(2, f.connection.skips)

        // An interval with no backlog returns the wait to one second.
        scheduler.advanceTimeBy(2_000)
        scheduler.runCurrent()
        overflow(listener, 301u)
        assertEquals(
            "a backlog after a quiet interval reseeds at once",
            calls + 4,
            f.connection.snapshotCalls,
        )
        overflow(listener, 401u)
        scheduler.advanceTimeBy(1_000)
        scheduler.runCurrent()
        assertEquals("one second later, not two", calls + 5, f.connection.snapshotCalls)
        assertEquals("fifth", seed())
        assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
        f.close(vm)
    }

    @Test
    fun noLaterSnapshotOvertakesThePendingSkip() {
        reseeds(100 to "first", 200 to "resynced")
        val vm = f.create()
        f.runCurrent()
        val listener = f.service.listeners.single()
        overflow(listener, 6u)
        val calls = f.connection.snapshotCalls
        val gate = CompletableDeferred<Unit>()
        f.connection.skipGate = gate
        overflow(listener, 101u)
        assertEquals(1, f.connection.skips)
        // A resync the core asks for meanwhile waits for the skip to reach the core.
        listener.onResyncRequired()
        scheduler.runCurrent()
        assertEquals("no snapshot before the skip lands", calls, f.connection.snapshotCalls)
        gate.complete(Unit)
        scheduler.runCurrent()
        assertEquals(calls + 1, f.connection.snapshotCalls)
        assertEquals("resynced", seed())
        f.close(vm)
    }

    @Test
    fun aFailedSkipLeavesTheOutputSkippedUntilTheDeferredReseed() {
        reseeds(100 to "first", 200 to "second")
        val vm = f.create()
        f.runCurrent()
        val listener = f.service.listeners.single()
        overflow(listener, 6u)
        val calls = f.connection.snapshotCalls
        f.connection.skipFailure = java.io.IOException("refresh-client failed")
        overflow(listener, 101u)
        assertEquals(1, f.connection.skips)
        listener.onPaneDelta(7u, 103u, "skipped".encodeToByteArray())
        scheduler.runCurrent()
        assertFalse(written("skipped"))
        scheduler.advanceTimeBy(1_000)
        scheduler.runCurrent()
        assertEquals(calls + 1, f.connection.snapshotCalls)
        assertEquals("second", seed())
        f.close(vm)
    }

    @Test
    fun closingATileWithASkipInFlightCancelsIt() {
        reseeds(100 to "first")
        val vm = f.create()
        f.runCurrent()
        val listener = f.service.listeners.single()
        overflow(listener, 6u)
        f.connection.skipGate = CompletableDeferred()
        overflow(listener, 101u)
        assertEquals(1, f.connection.skips)
        f.close(vm)
        scheduler.runCurrent()
        assertFalse(f.connection.skipGate!!.isCompleted)
    }

    @Test
    fun theIntervalRunsFromTheEndOfASlowReseed() {
        reseeds(100 to "slow", 200 to "next")
        val vm = f.create()
        f.runCurrent()
        val listener = f.service.listeners.single()
        val calls = f.connection.snapshotCalls
        val gate = CompletableDeferred<Unit>()
        f.connection.snapshotGates.add(gate)
        overflow(listener, 6u)
        scheduler.advanceTimeBy(1_500)
        gate.complete(Unit)
        scheduler.runCurrent()
        assertEquals("slow", seed())
        overflow(listener, 101u)
        assertEquals(
            "a backlog right after a slow reseed still waits",
            calls + 1,
            f.connection.snapshotCalls,
        )
        scheduler.advanceTimeBy(1_000)
        scheduler.runCurrent()
        assertEquals("next", seed())
        f.close(vm)
    }

    @Test
    fun aNewConnectionStartsTheThrottleAfresh() {
        reseeds(100 to "first")
        val vm = f.create()
        f.runCurrent()
        overflow(f.service.listeners.single(), 6u)
        assertEquals("first", seed())
        // The old connection's cooldown is still running when it's lost, and recovery reattaches.
        val replacement = FakeConnection(snapshot(5u, "attached"))
        f.service.connections.add(replacement)
        f.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        scheduler.runCurrent()
        f.recover(vm)
        scheduler.runCurrent()
        assertEquals(1, f.connection.detaches)
        assertEquals("attached", seed())
        replacement.snapshots.clear()
        replacement.snapshots.add(snapshot(100u, "fresh"))
        val listener = f.service.listeners.last()
        overflow(listener, 6u)
        assertEquals("its first backlog reseeds at once", "fresh", seed())
        listener.onPaneDelta(7u, 101u, "live".encodeToByteArray())
        scheduler.runCurrent()
        assertTrue("and its output is parsed, not skipped", written("live"))
        f.close(vm)
    }
}
