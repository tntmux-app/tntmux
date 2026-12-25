package com.tntmux.diagnostics

import com.tntmux.core.testing.FakeEnergyClock
import com.tntmux.core.workspace.NeighbourPresentation
import com.tntmux.core.workspace.ReseedReason
import com.tntmux.core.workspace.snapshotBytes
import com.tntmux.ffi.PaneSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TileEnergyTest {
    private class Sink : TileSink {
        var now = 1_000L
        var activity = 0
        var ids = 0L

        override fun nextId() = ++ids

        val returns = mutableListOf<ReturnEntry>()
        val frames = mutableListOf<Pair<Long, Long>>()
        val reseeds = mutableListOf<ReseedEntry>()

        override fun elapsedMs() = now

        override fun activity() {
            activity++
        }

        override fun returned(tile: String, event: ReturnEntry) {
            returns += event
        }

        override fun firstFrame(id: Long, ms: Long) {
            frames += id to ms
        }

        override fun reseeded(tile: String, event: ReseedEntry) {
            reseeds += event
        }
    }

    private val shown = setOf<Any>(Any())

    @Test
    fun visibilityClassesFollowPresentersPausesAndExposure() {
        val sink = Sink()
        val tile = TileRecorder("t1", sink)
        // A new tile waits for its first presenter: that is the tile appearing, not a return.
        tile.presentation(emptySet(), foreground = true)
        assertEquals(VisibilityClass.GRACE, tile.visibility)
        tile.presentation(shown, foreground = true)
        assertEquals(VisibilityClass.VISIBLE, tile.visibility)
        tile.partiallyExposed(true)
        assertEquals(VisibilityClass.PARTIAL, tile.visibility)
        // A shown tile nobody watches is slowed (`TileFrameRates`) whether or not it's partly
        // exposed.
        tile.reduced(true)
        assertEquals(VisibilityClass.REDUCED, tile.visibility)
        tile.reseed(ReseedReason.RESYNC, 1)
        assertTrue("a slowed tile is in view", sink.reseeds.removeLast().visibleResync)
        tile.reduced(false)
        assertEquals(VisibilityClass.PARTIAL, tile.visibility)
        tile.presentation(setOf(NeighbourPresentation()), foreground = true)
        assertEquals(VisibilityClass.NEIGHBOUR, tile.visibility)
        tile.presentation(setOf(NeighbourPresentation(), Any()), foreground = true)
        assertEquals(
            "a shown tile in the fullscreen set is not a neighbour",
            VisibilityClass.PARTIAL,
            tile.visibility,
        )
        sink.now += 500
        tile.presentation(emptySet(), foreground = true)
        assertEquals(VisibilityClass.GRACE, tile.visibility)
        tile.output(10)
        sink.now += 5_000
        tile.visibility(wanted = false, foreground = true)
        assertEquals(VisibilityClass.PAUSED, tile.visibility)
        tile.output(7)
        tile.presentation(emptySet(), foreground = false)
        assertEquals(VisibilityClass.BACKGROUND, tile.visibility)
        tile.output(3)
        tile.input()
        assertEquals(10L, tile.bytes.get(VisibilityClass.GRACE.ordinal))
        assertEquals(7L, tile.bytes.get(VisibilityClass.PAUSED.ordinal))
        assertEquals(3L, tile.bytes.get(VisibilityClass.BACKGROUND.ordinal))
        assertEquals(4, sink.activity)
        sink.now += 1_000
        val millis = tile.millisNow(sink.now)
        assertEquals(500L, millis[VisibilityClass.PARTIAL.ordinal])
        assertEquals(5_000L, millis[VisibilityClass.GRACE.ordinal])
        assertEquals(
            "the current stretch counts too",
            1_000L,
            millis[VisibilityClass.BACKGROUND.ordinal],
        )
        assertTrue("no return without a pause", sink.returns.isEmpty())
    }

    @Test
    fun returnsAreTimedFromTheRevealToLiveAndThenToTheFirstFrame() {
        val sink = Sink()
        val tile = TileRecorder("t1", sink)
        tile.presentation(shown, foreground = true)
        // Background: paused immediately, back after an hour, revalidated over the old connection.
        tile.presentation(shown, foreground = false)
        tile.visibility(wanted = false, foreground = false)
        sink.now += 3_600_000
        tile.presentation(shown, foreground = true)
        tile.visibility(wanted = true, foreground = true)
        tile.reseed(ReseedReason.VISIBILITY, 4_096)
        sink.now += 180
        tile.live(suspended = true, reconnecting = null)
        assertTrue("not live yet", sink.returns.isEmpty())
        tile.live(suspended = false, reconnecting = null)
        val back = sink.returns.single()
        assertEquals(listOf("return", "revalidated"), listOf(back.kind, back.path))
        assertEquals(180L, back.latencyMs)
        assertEquals(3_600_000L, back.pausedMs)
        assertEquals(4_096L, back.refreshBytes)
        assertEquals("return", sink.reseeds.single().reason)
        // The first frame drawn after Live is timed from Live, and only that one.
        sink.now += 16
        tile.frameDrawn(sink.now)
        tile.frameDrawn(sink.now + 16)
        assertEquals(listOf(back.id to 16L), sink.frames)
        tile.live(suspended = false, reconnecting = null)
        assertEquals("one return per pause", 1, sink.returns.size)

        // Hidden past the grace, then revealed over a reconnect.
        tile.presentation(emptySet(), foreground = true)
        tile.visibility(wanted = false, foreground = true)
        sink.now += 60_000
        tile.presentation(shown, foreground = true)
        tile.visibility(wanted = true, foreground = true)
        tile.reseed(ReseedReason.VISIBILITY, 10)
        tile.live(suspended = false, reconnecting = Any())
        assertEquals(
            listOf("reveal", "reconnected", 60_000L),
            sink.returns.last().let { listOf(it.kind, it.path, it.pausedMs) },
        )

        // A handoff between presenters within one frame is not a return.
        val handoffs = sink.returns.size
        tile.presentation(emptySet(), foreground = true)
        tile.presentation(shown, foreground = true)
        assertEquals(handoffs, sink.returns.size)
        // Back within the grace: local, nothing refreshed.
        tile.presentation(emptySet(), foreground = true)
        sink.now += 1_000
        tile.presentation(shown, foreground = true)
        assertEquals(
            listOf("reveal", "local", 0L),
            sink.returns.last().let { listOf(it.kind, it.path, it.latencyMs) },
        )
        // A reveal reseed without a recorded pause is named a reveal.
        tile.reseed(ReseedReason.VISIBILITY, 1)
        assertEquals("reveal", sink.reseeds.last().reason)
    }

    @Test
    fun reseedsNameTheirReasonAndFlagResyncsOfTilesInView() {
        val sink = Sink()
        val tile = TileRecorder("t1", sink)
        tile.presentation(shown, foreground = true)
        tile.reseed(ReseedReason.RESYNC, 100)
        tile.reseed(ReseedReason.STRUCTURE, 200)
        tile.reseed(ReseedReason.attach(null), 300)
        tile.reseed(ReseedReason.attach(Any()), 400)
        tile.partiallyExposed(true)
        tile.reseed(ReseedReason.RESYNC, 1)
        tile.presentation(emptySet(), foreground = true)
        tile.reseed(ReseedReason.RESYNC, 1)
        assertEquals(
            listOf(
                ReseedEntry(0, "resync", 100, "visible", visibleResync = true),
                ReseedEntry(0, "structure", 200, "visible"),
                ReseedEntry(0, "attach", 300, "visible"),
                ReseedEntry(0, "reconnect", 400, "visible"),
                ReseedEntry(0, "resync", 1, "partial", visibleResync = true),
                ReseedEntry(0, "resync", 1, "grace"),
            ),
            sink.reseeds,
        )
        val pane =
            PaneSnapshot(
                1u,
                0u,
                0u,
                80u,
                24u,
                false,
                listOf(ByteArray(10), ByteArray(5)),
                ByteArray(7),
            )
        assertEquals(44L, snapshotBytes(listOf(pane, pane)))
    }

    @Test
    fun closedTilesStopAndOnlyShownTilesAwaitAFirstFrame() {
        // Restored by the service with no UI: never presented, so its first showing is a return.
        val restoredSink = Sink()
        val restored = TileRecorder("r", restoredSink)
        restored.presentation(emptySet(), foreground = false)
        restored.visibility(wanted = false, foreground = false)
        restoredSink.now += 60_000
        restored.presentation(shown, foreground = true)
        restored.visibility(wanted = true, foreground = true)
        restored.live(suspended = false, reconnecting = null)
        assertEquals(
            listOf("return", "revalidated"),
            restoredSink.returns.single().let { listOf(it.kind, it.path) },
        )

        val sink = Sink()
        val tile = TileRecorder("t1", sink)
        tile.presentation(shown, foreground = true)
        // Hidden before the app left: revealed later, not returned to.
        tile.presentation(emptySet(), foreground = true)
        sink.now += 100
        tile.presentation(emptySet(), foreground = false)
        tile.visibility(wanted = false, foreground = false)
        sink.now += 10_000
        tile.presentation(setOf(NeighbourPresentation()), foreground = true)
        tile.visibility(wanted = true, foreground = true)
        tile.live(suspended = false, reconnecting = null)
        assertEquals("reveal", sink.returns.single().kind)
        tile.frameDrawn(sink.now)
        assertTrue("a dormant neighbour never draws", sink.frames.isEmpty())
        tile.presentation(shown, foreground = true)
        tile.visibility(wanted = false, foreground = true)
        tile.visibility(wanted = true, foreground = true)
        tile.live(suspended = false, reconnecting = null)
        tile.frameDrawn(sink.now - 1)
        assertTrue("a frame drawn before Live is not its first", sink.frames.isEmpty())
        tile.frameDrawn(sink.now)
        assertEquals(listOf(sink.returns.last().id to 0L), sink.frames)
        sink.now += 1_000
        tile.closed()
        tile.closed()
        val frozen = tile.millisNow(sink.now)
        sink.now += 60_000
        tile.presentation(emptySet(), foreground = true)
        assertTrue(tile.isClosed)
        assertEquals(frozen.toList(), tile.millisNow(sink.now).toList())
        assertEquals(VisibilityClass.VISIBLE, tile.visibility)
    }

    @Test
    fun framesCountIdleDamageBlinksAndRaisedRateTimeWithoutTimers() {
        val clock = FakeEnergyClock().apply { elapsed = 0 }
        var blinks = 0L
        var boosted = 1
        val sink = Sink()
        val waiting = TileRecorder("t1", sink)
        val frames = FrameRecorder(clock, { blinks }, { boosted }) { listOf(waiting) }
        // Coming to the foreground settles for 2 s; the input lands as it ends.
        clock.elapsed = -2_000
        frames.foreground(true)
        clock.elapsed = 0
        frames.displayRate(120f)
        frames.activity()
        // Each frame is classified once drawn, by what it repainted.
        clock.elapsed = 100
        frames.onDraw(500, content = true)
        assertEquals("active", 0L, frames.idleFrames.get())
        // Idle from 1 s after the input, first a frame that repainted nothing.
        clock.elapsed = 2_100
        frames.onDraw(0, content = false)
        assertEquals(1L, frames.idleNoDamage.get())
        // Then one that repainted a blink's row.
        blinks = 1
        clock.elapsed = 2_200
        frames.onDraw(20, content = false)
        assertEquals(1L, frames.idleBlinks.get())
        // Then one that repainted something else.
        clock.elapsed = 2_300
        frames.onDraw(380, content = false)
        assertEquals(1L, frames.idleOther.get())
        assertEquals(3L, frames.idleFrames.get())
        assertEquals(1L, frames.idleNoDamage.get())
        assertEquals(1L, frames.idleBlinks.get())
        assertEquals(4L, frames.frames.get())
        assertEquals(900L, frames.repaintedPixels.get())
        assertEquals("idle from 1 s after the input, at 120 Hz", 1_300L, frames.raisedIdleMs.get())
        // A long idle stretch ended by output is banked even with no frame in it.
        clock.elapsed = 60_000
        frames.activity()
        assertEquals(1_300L + 57_700, frames.raisedIdleMs.get())
        assertEquals(1_300L + 57_700, frames.requestIdleMs.get())
        frames.displayRate(60f)
        boosted = 0
        clock.elapsed = 65_000
        frames.settle()
        assertEquals("60 Hz idle is not raised", 59_000L, frames.raisedIdleMs.get())
        assertEquals("no terminal holds the 120 Hz request", 59_000L, frames.requestIdleMs.get())
        // A boost edge banks the time before it under the old count.
        boosted = 1
        clock.elapsed = 66_000
        frames.boostChanged()
        assertEquals(59_000L, frames.requestIdleMs.get())
        boosted = 0
        clock.elapsed = 66_500
        frames.boostChanged()
        assertEquals("held for half a second while idle", 59_500L, frames.requestIdleMs.get())
        clock.elapsed = 67_000
        frames.settle()
        assertEquals(59_500L, frames.requestIdleMs.get())
        frames.foreground(false)
        frames.displayRate(120f)
        clock.elapsed = 90_000
        frames.settle()
        assertEquals("background time never counts", 59_000L, frames.raisedIdleMs.get())
        assertEquals(120f, frames.maxRate)
        frames.displayRate(90f)
        assertEquals(120f, frames.maxRate)
        assertTrue("no tile went live, so none waits for a frame", sink.frames.isEmpty())
        // Coming back is activity, and it settles for 3 s: the entry's own frames are not idle.
        clock.elapsed = 200_000
        frames.foreground(true)
        clock.elapsed = 200_200
        frames.onDraw(1, content = false)
        clock.elapsed = 202_400
        frames.onDraw(1, content = false)
        clock.elapsed = 202_900
        frames.onDraw(1, content = false)
        assertEquals(3L, frames.idleFrames.get())
        assertEquals("no idle time while settling", 59_000L, frames.raisedIdleMs.get())
        // Losing window focus (leaving, the shade, a dialog) settles like an entry.
        frames.focus(false)
        clock.elapsed = 205_000
        frames.onDraw(1, content = false)
        assertEquals("the transition's frame is not idle", 3L, frames.idleFrames.get())
        // An unfocused window that keeps redrawing is still idle like any other.
        clock.elapsed = 210_000
        frames.onDraw(1, content = false)
        assertEquals(4L, frames.idleFrames.get())
        // Activity during a settle never shortens it.
        clock.elapsed = 210_200
        frames.focus(true)
        clock.elapsed = 210_300
        frames.activity()
        clock.elapsed = 212_500
        frames.onDraw(1, content = false)
        assertEquals("still settling at 212.5 s", 4L, frames.idleFrames.get())
        clock.elapsed = 213_300
        frames.onDraw(1, content = false)
        clock.elapsed = 213_400
        frames.onDraw(1, content = false)
        assertEquals("settled, focused and idle again", 6L, frames.idleFrames.get())
        assertEquals(
            "idle after each settle, focused or not",
            59_000L + 4_500,
            frames.raisedIdleMs.get(),
        )
    }

    // Named before frames measured repainted pixels instead of rows: the coverage baselines list
    // it.
    @Test
    fun framesSampleSnapshotsBuiltRowsRecordedAndTheCurrentDisplayRate() {
        var built = 5L
        val frames = FrameRecorder(FakeEnergyClock(), { 0L }, { 0 }, { built }) { emptyList() }
        assertNull("no terminal has reported a rate yet", frames.displayRateNow)
        frames.onDraw(3, content = true)
        assertEquals(3L, frames.repaintedPixels.get())
        assertEquals(
            "frames land on the render thread, which never samples snapshots",
            0L,
            frames.snapshotsBuilt.get(),
        )
        frames.settle()
        assertEquals(5L, frames.snapshotsBuilt.get())
        built = 9
        frames.displayRate(90f)
        frames.onDraw(5, content = true)
        assertEquals(8L, frames.repaintedPixels.get())
        frames.foreground(true)
        assertEquals(9L, frames.snapshotsBuilt.get())
        assertEquals(90f, frames.displayRateNow)
    }

    @Test
    fun aGraceReturnIsLocalOnlyForAShownTileInTheForegroundAndOnlyAReturnOnScreenWaitsForAFrame() {
        val sink = Sink()
        // Never presented: its first showing after the grace is not a return.
        val fresh = TileRecorder("t1", sink)
        fresh.presentation(emptySet(), foreground = true)
        sink.now += 100
        fresh.presentation(shown, foreground = true)
        // Shown before, but back in a background app: no local return either.
        fresh.presentation(emptySet(), foreground = true)
        sink.now += 100
        fresh.presentation(shown, foreground = false)
        // Wanted again without a pause: nothing to return from.
        fresh.visibility(wanted = true, foreground = true)
        fresh.live(suspended = false, reconnecting = null)
        assertTrue(sink.returns.isEmpty())
        // A return going live with no presenter, or only as a fullscreen neighbour, draws no frame
        // to wait for.
        for (presenters in listOf(emptySet(), setOf<Any>(NeighbourPresentation()))) {
            val tile = TileRecorder("t2", sink)
            tile.presentation(shown, foreground = true)
            tile.visibility(wanted = false, foreground = true)
            tile.presentation(presenters, foreground = true)
            tile.visibility(wanted = true, foreground = true)
            tile.live(suspended = false, reconnecting = null)
            tile.frameDrawn(sink.now)
        }
        assertTrue(sink.frames.isEmpty())
        assertEquals(listOf("reveal", "reveal"), sink.returns.map { it.kind })
    }

    @Test
    fun theFirstFrameToShowNewScreensAfterAReturnTimesItOnce() {
        val sink = Sink()
        val tile = TileRecorder("t1", sink)
        tile.presentation(shown, foreground = true)
        tile.presentation(shown, foreground = false)
        tile.visibility(wanted = false, foreground = false)
        tile.presentation(shown, foreground = true)
        tile.visibility(wanted = true, foreground = true)
        tile.live(suspended = false, reconnecting = null)
        val clock = FakeEnergyClock().apply { elapsed = sink.now }
        val frames = FrameRecorder(clock, { 0L }, { 0 }) { listOf(tile) }
        clock.elapsed += 10
        frames.onDraw(4_000, content = false)
        assertTrue(
            "a frame with no new screen (a blink, chrome) isn't the return's",
            sink.frames.isEmpty(),
        )
        clock.elapsed += 6
        frames.onDraw(64_000, content = true)
        clock.elapsed += 16
        frames.onDraw(64_000, content = true)
        assertEquals(listOf(sink.returns.single().id to 16L), sink.frames)
        assertEquals(3L, frames.frames.get())
        // A new screen that changed nothing visible shows without a frame: the return it ends
        // counts no frame.
        sink.now = clock.elapsed
        tile.presentation(shown, foreground = false)
        tile.visibility(wanted = false, foreground = false)
        tile.presentation(shown, foreground = true)
        tile.visibility(wanted = true, foreground = true)
        tile.live(suspended = false, reconnecting = null)
        clock.elapsed += 12
        frames.onDraw(0, content = true)
        assertEquals(sink.returns.last().id to 12L, sink.frames.last())
        assertEquals(3L, frames.frames.get())
        assertEquals(132_000L, frames.repaintedPixels.get())
    }

    @Test
    fun outputCapTimeCountsWhileTheCapIsOnInTheForeground() {
        val clock = FakeEnergyClock().apply { elapsed = 0 }
        val frames = FrameRecorder(clock, { 0L }, { 0 }) { emptyList() }
        frames.outputCap(true)
        clock.elapsed = 5_000
        frames.settle()
        assertEquals("background time never counts", 0L, frames.outputCapMs.get())
        frames.foreground(true)
        clock.elapsed = 8_000
        frames.onDraw(1, content = false)
        clock.elapsed = 9_000
        frames.activity()
        assertEquals("draws and input do not interrupt it", 4_000L, frames.outputCapMs.get())
        clock.elapsed = 10_000
        frames.outputCap(false)
        clock.elapsed = 30_000
        frames.settle()
        assertEquals("banked up to the switch, none after", 5_000L, frames.outputCapMs.get())
        frames.outputCap(true)
        clock.elapsed = 31_000
        frames.foreground(false)
        clock.elapsed = 40_000
        frames.settle()
        assertEquals(6_000L, frames.outputCapMs.get())
    }
}
