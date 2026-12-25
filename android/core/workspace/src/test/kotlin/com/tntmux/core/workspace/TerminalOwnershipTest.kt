package com.tntmux.core.workspace

import com.tntmux.core.input.BracketedPasteModeTracker
import com.tntmux.core.input.LatchState
import com.tntmux.core.input.ModifierLatch
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.testing.ATTACH_CAPTURES
import com.tntmux.core.testing.NoTileEnergy
import com.tntmux.core.testing.TerminalFixture
import com.tntmux.core.testing.host
import com.tntmux.core.testing.snapshot
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.StructureEvent
import com.tntmux.ffi.StructureKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalOwnershipTest {
    @Test
    fun replacementClosesUnpresentedResourcesButWaitsForPresentedResourceDismissal() {
        val owner = TerminalResourceOwner<Resource>(Resource::close)
        val first = Resource()
        val second = Resource()
        val third = Resource()
        assertTrue(owner.publish(TerminalOwnedBaseline(first)))
        owner.presented(first)
        assertTrue(owner.publish(TerminalOwnedBaseline(second)))
        assertSame(second, owner.resource.value)
        assertEquals(0, first.closes)
        assertTrue(owner.publish(TerminalOwnedBaseline(third)))
        assertEquals(1, second.closes)
        owner.dismissed(first)
        owner.dismissed(first)
        assertEquals(1, first.closes)
        assertEquals(0, third.closes)
        owner.close()
        owner.close()
        assertEquals(1, third.closes)
        assertNull(owner.resource.value)
    }

    @Test
    fun presentingReplacementReleasesRetiredResourcesAndLateDismissalsAreHarmless() {
        val owner = TerminalResourceOwner<Resource>(Resource::close)
        val old = Resource()
        val current = Resource()
        owner.publish(TerminalOwnedBaseline(old))
        owner.presented(old)
        owner.publish(TerminalOwnedBaseline(current))
        owner.presented(current)
        assertEquals(1, old.closes)
        owner.dismissed(old)
        assertEquals(1, old.closes)
        owner.dismissed(current)
        assertEquals(0, current.closes) // still the active engine, just not displayed
        owner.clear()
        assertEquals(1, current.closes)
        owner.clear()
        assertNull(owner.resource.value)
    }

    @Test
    fun closePreservesOnlyTheAdoptedViewUntilItIsDismissed() {
        val owner = TerminalResourceOwner<Resource>(Resource::close)
        val adopted = Resource()
        val unpresented = Resource()
        owner.publish(TerminalOwnedBaseline(adopted))
        owner.presented(adopted)
        owner.publish(TerminalOwnedBaseline(unpresented))
        owner.close()
        owner.close()
        owner.presented(unpresented) // a late UI callback cannot acquire a closed owner
        assertEquals(0, adopted.closes)
        assertEquals(1, unpresented.closes)
        assertNull(owner.resource.value)
        owner.dismissed(adopted)
        owner.dismissed(adopted)
        assertEquals(1, adopted.closes)
        val rejected = Resource()
        val baseline = TerminalOwnedBaseline(rejected)
        assertFalse(owner.publish(baseline))
        owner.discard(baseline)
        assertEquals(1, rejected.closes)
    }

    @Test
    fun closingCurrentPresentedResourceDefersItsReleaseAndClearResetsModes() {
        val owner = TerminalResourceOwner<Resource>(Resource::close)
        val resource = Resource()
        owner.publish(
            TerminalOwnedBaseline(resource, BracketedPasteModeTracker().apply { accept(DISABLE) }),
        )
        assertFalse(owner.useBracketedPaste)
        owner.presented(resource)
        owner.clear()
        assertTrue(owner.useBracketedPaste) // unknown starts conservatively bracketed
        assertEquals(0, resource.closes)
        owner.close()
        owner.dismissed(resource)
        assertEquals(1, resource.closes)

        val nextOwner = TerminalResourceOwner<Resource>(Resource::close)
        val next = Resource()
        nextOwner.publish(TerminalOwnedBaseline(next))
        nextOwner.presented(next)
        nextOwner.close()
        assertEquals(0, next.closes)
        nextOwner.dismissed(next)
        assertEquals(1, next.closes)
        TerminalResourceOwner<Resource>(Resource::close).close()
    }

    @Test
    fun preparedBaselinesAreConsumedOnceWhetherDiscardedPublishedOrRejected() {
        val owner = TerminalResourceOwner<Resource>(Resource::close)
        val discarded = Resource()
        val baseline = TerminalOwnedBaseline(discarded)
        owner.discard(baseline)
        owner.discard(baseline)
        assertEquals(1, discarded.closes)
        ownershipExpect<IllegalStateException> { owner.publish(baseline) }
        val accepted = Resource()
        val active = TerminalOwnedBaseline(accepted)
        owner.publish(active)
        owner.discard(active)
        ownershipExpect<IllegalStateException> { owner.publish(active) }
        assertEquals(0, accepted.closes)
        owner.close()
        assertEquals(1, accepted.closes)
    }

    @Test
    fun onlyCurrentGenerationWritesAffectResourceOrPasteModeAndReplacementResetsParser() {
        val owner = TerminalResourceOwner<Resource>(Resource::close)
        val resource = Resource()
        val writes = mutableListOf<Pair<Resource, List<Byte>>>()
        val write: (Resource, ByteArray) -> Unit = { target, bytes ->
            writes.add(target to bytes.toList())
        }
        owner.activateWriteGeneration(7)
        owner.write(ENABLE, 7, write) // no resource
        owner.withCurrent { error("no current resource") }
        owner.publish(
            TerminalOwnedBaseline(resource, BracketedPasteModeTracker().apply { accept(DISABLE) }),
        )
        owner.write(byteArrayOf(), 7, write)
        owner.write(ENABLE, 6, write)
        assertFalse(owner.useBracketedPaste)
        assertTrue(writes.isEmpty())
        owner.write(ENABLE.copyOfRange(0, 3), 7, write)
        owner.write(ENABLE.copyOfRange(3, ENABLE.size), 7, write)
        assertTrue(owner.useBracketedPaste)
        owner.write(DISABLE, 7, write)
        assertFalse(owner.useBracketedPaste)
        assertEquals(
            listOf(ENABLE.take(3), ENABLE.drop(3), DISABLE.toList()),
            writes.map { it.second },
        )
        assertTrue(writes.all { it.first === resource })
        owner.withCurrent { assertSame(resource, it) }
        owner.write(DISABLE.copyOfRange(0, 3), 7, write)
        val replacement = Resource()
        owner.publish(TerminalOwnedBaseline(replacement))
        owner.write(DISABLE.copyOfRange(3, DISABLE.size), 7, write)
        assertTrue(owner.useBracketedPaste) // old parser prefix must not leak into a fresh baseline
        owner.write(ENABLE, 7, write)
        assertTrue(owner.useBracketedPaste)
        owner.close()
        assertTrue(owner.useBracketedPaste)
        val before = writes.size
        owner.write(ENABLE, 7, write)
        assertEquals(before, writes.size)
    }

    @Test
    fun failedNativeWriteDoesNotAdvancePasteMode() {
        val owner = TerminalResourceOwner<Resource>(Resource::close)
        val resource = Resource()
        owner.publish(
            TerminalOwnedBaseline(resource, BracketedPasteModeTracker().apply { accept(DISABLE) }),
        )
        owner.activateWriteGeneration(1)
        val original = IllegalStateException("write failed")
        assertSame(
            original,
            ownershipExpect<IllegalStateException> {
                owner.write(ENABLE, 1) { _, _ -> throw original }
            },
        )
        assertFalse(owner.useBracketedPaste)
        owner.close()
        assertEquals(1, resource.closes)
    }

    @Test
    fun ctrlLatchIsOneShotAndDoesNotActivateOtherModifiers() {
        val modifiers = LatchingModifierManager()
        assertFalse(modifiers.isCtrlActive())
        assertFalse(modifiers.isAltActive())
        assertFalse(modifiers.isShiftActive())
        modifiers.toggle(TerminalModifier.CTRL, lock = false)
        assertTrue(modifiers.isCtrlActive())
        modifiers.clearTransients()
        assertFalse(modifiers.isCtrlActive())
        modifiers.toggle(TerminalModifier.CTRL, lock = false)
        modifiers.toggle(TerminalModifier.CTRL, lock = false)
        assertFalse(modifiers.isCtrlActive())
        // Each extra-row modifier is independent: tap arms one key, long-press locks.
        modifiers.toggle(TerminalModifier.ALT, lock = false)
        assertTrue(modifiers.isAltActive())
        assertFalse(modifiers.isCtrlActive())
        assertFalse(modifiers.isShiftActive())
        modifiers.toggle(TerminalModifier.SHIFT, lock = true)
        modifiers.clearTransients()
        assertFalse(modifiers.isAltActive())
        assertTrue(modifiers.isShiftActive())
        assertEquals(LatchState.LOCKED, modifiers.latch.value.state(TerminalModifier.SHIFT))
        modifiers.toggle(TerminalModifier.CTRL, lock = true)
        assertTrue(modifiers.isCtrlActive())
        modifiers.clearTransients()
        assertTrue("A locked Ctrl survives keys", modifiers.isCtrlActive())
        modifiers.clear()
        assertEquals(ModifierLatch(), modifiers.latch.value)
        assertFalse(modifiers.isCtrlActive())
        assertFalse(modifiers.isShiftActive())
    }

    @Test
    fun inputQueueCopiesPayloadsAndCoalescesOnlyMatchingKeysAcrossNoPasteBarrier() {
        val buffer = BoundedInputBuffer()
        val source = byteArrayOf(1, 2)
        assertTrue(buffer.offer(1, 2u, source))
        source[0] = 99
        assertTrue(buffer.offer(1, 2u, byteArrayOf(3)))
        assertTrue(buffer.offer(2, 2u, byteArrayOf(4)))
        assertTrue(buffer.offer(2, 3u, byteArrayOf(5)))
        assertTrue(buffer.offerPaste(2, 3u, source, true))
        source[1] = 88
        assertTrue(buffer.offer(2, 3u, byteArrayOf(6)))
        assertEquals(8, buffer.retainedBytes)
        for ((generation, pane, bytes) in
            listOf(
                Triple(1L, 2uL, byteArrayOf(1, 2, 3)),
                Triple(2L, 2uL, byteArrayOf(4)),
                Triple(2L, 3uL, byteArrayOf(5)),
            )) {
            val event = buffer.poll() as PendingKeyInput
            assertEquals(generation, event.generation)
            assertEquals(pane, event.paneId)
            assertArrayEquals(bytes, event.payload())
            buffer.release(event)
        }
        val paste = buffer.poll() as PendingPasteInput
        assertTrue(paste.bracketed)
        assertArrayEquals(byteArrayOf(99, 2), paste.payload)
        buffer.release(paste)
        val last = buffer.poll() as PendingKeyInput
        assertArrayEquals(byteArrayOf(6), last.payload())
        buffer.release(last)
        assertNull(buffer.poll())
        assertEquals(0, buffer.retainedBytes)
    }

    @Test
    fun keyItemAndTotalByteBoundsAreInclusiveAndReleasedCapacityIsReusable() {
        val buffer = BoundedInputBuffer()
        val item = ByteArray(INPUT_ITEM_BYTE_CAPACITY) { 7 }
        assertFalse(buffer.offer(1, 1u, ByteArray(item.size + 1)))
        repeat(INPUT_BYTE_CAPACITY / item.size) { assertTrue(buffer.offer(1, 1u, item)) }
        assertEquals(INPUT_BYTE_CAPACITY, buffer.retainedBytes)
        assertFalse(buffer.offer(1, 1u, byteArrayOf(8)))
        val first = buffer.poll() as PendingKeyInput
        assertArrayEquals(item, first.payload())
        assertFalse(buffer.offer(1, 1u, byteArrayOf(8))) // in-flight bytes still count
        buffer.release(first)
        assertTrue(buffer.offer(1, 1u, item))
        buffer.clear()
        assertEquals(0, buffer.retainedBytes)
        assertTrue(buffer.offer(1, 1u, byteArrayOf(9)))
    }

    @Test
    fun keyAndPasteBudgetsAreIndependentAndClearPreservesInFlightAccounting() {
        val buffer = BoundedInputBuffer()
        assertFalse(buffer.offerPaste(1, 1u, byteArrayOf(), false))
        assertFalse(buffer.offerPaste(1, 1u, ByteArray(PASTE_BYTE_CAPACITY + 1), false))
        val fullPaste = ByteArray(PASTE_BYTE_CAPACITY) { 6 }
        assertTrue(buffer.offerPaste(1, 1u, fullPaste, false))
        fullPaste[0] = 9
        assertFalse(buffer.offerPaste(1, 1u, byteArrayOf(1), false))
        repeat(INPUT_BYTE_CAPACITY / INPUT_ITEM_BYTE_CAPACITY) {
            assertTrue(buffer.offer(1, 1u, ByteArray(INPUT_ITEM_BYTE_CAPACITY)))
        }
        assertEquals(PASTE_BYTE_CAPACITY + INPUT_BYTE_CAPACITY, buffer.retainedBytes)
        val inFlight = buffer.poll() as PendingPasteInput
        assertFalse(inFlight.bracketed)
        assertEquals(6.toByte(), inFlight.payload[0])
        ownershipExpect<IllegalStateException> { buffer.poll() }
        buffer.clear()
        assertEquals(PASTE_BYTE_CAPACITY, buffer.retainedBytes)
        ownershipExpect<IllegalStateException> {
            buffer.release(PendingPasteInput(1, 1u, byteArrayOf(1), false))
        }
        assertEquals(PASTE_BYTE_CAPACITY, buffer.retainedBytes)
        buffer.release(inFlight)
        ownershipExpect<IllegalStateException> { buffer.release(inFlight) }
        assertNull(buffer.poll())
        assertEquals(0, buffer.retainedBytes)
        assertTrue(buffer.offerPaste(1, 1u, fullPaste, false))
        buffer.clear()
        assertEquals(0, buffer.retainedBytes)
    }

    @Test
    fun inputEventCapacityRejectsBothKindsWithoutDroppingAlreadyQueuedWork() {
        val buffer = BoundedInputBuffer()
        repeat(256) { index ->
            assertTrue(buffer.offer(1, index.toULong(), byteArrayOf(index.toByte())))
        }
        assertFalse(buffer.offer(1, 999u, byteArrayOf(1)))
        assertFalse(buffer.offerPaste(1, 999u, byteArrayOf(1), false))
        // Coalescing does not add an event, so remains legal at the event limit.
        assertTrue(buffer.offer(1, 255u, byteArrayOf(42)))
        repeat(256) { index ->
            val event = buffer.poll() as PendingKeyInput
            assertEquals(index.toULong(), event.paneId)
            assertArrayEquals(
                if (index == 255) byteArrayOf(index.toByte(), 42) else byteArrayOf(index.toByte()),
                event.payload(),
            )
            buffer.release(event)
        }
        assertNull(buffer.poll())
        assertEquals(0, buffer.retainedBytes)
    }

    @Test
    fun inboundMergeRequiresSameGenerationPaneAndNonWrappingContiguousSequence() {
        val first = delta(sequence = 1u, bytes = byteArrayOf(1))
        val next = delta(sequence = 2u, bytes = byteArrayOf(2))
        assertTrue(first.canMerge(next))
        assertFalse(first.canMerge(next.copy(generation = 2)))
        assertFalse(first.canMerge(next.copy(paneId = 2u)))
        assertFalse(first.canMerge(next.copy(firstSequence = 3u)))
        assertFalse(
            first.copy(lastSequence = ULong.MAX_VALUE).canMerge(next.copy(firstSequence = 0u)),
        )
        val merged = first.merge(next)
        assertEquals(1uL, merged.firstSequence)
        assertEquals(2uL, merged.lastSequence)
        assertEquals(2, merged.eventCount)
        assertEquals(2, merged.retainedBytes)
        assertEquals(
            listOf(listOf(1.toByte()), listOf(2.toByte())),
            merged.chunks.map { it.toList() },
        )
    }

    @Test
    fun controllerExposesItsServiceSignInsHostKeyAndExposureToTheDesktop() {
        val f = TerminalFixture()
        val exposures = mutableListOf<Boolean>()
        val reductions = mutableListOf<Boolean>()
        f.energy =
            object : com.tntmux.core.workspace.TileEnergy by NoTileEnergy {
                override fun partiallyExposed(partial: Boolean) {
                    exposures += partial
                }

                override fun reduced(reduced: Boolean) {
                    reductions += reduced
                }
            }
        val vm = f.create()
        f.runCurrent()
        // The tile's Tailscale sign-in prompt reads these; the desktop reports exposure.
        assertSame(f.service.signIns, vm.signIns)
        assertEquals(SignInHost(host().address, host().port, host().user), vm.signInHost)
        vm.setPartiallyExposed(true)
        vm.setPartiallyExposed(false)
        assertEquals(
            "the desktop's exposure reaches the tile's energy recorder",
            listOf(true, false),
            exposures,
        )
        // A slowed tile's rate reaches its engines and its energy recorder, once per change.
        vm.setOutputRate(10)
        vm.setOutputRate(10)
        vm.setOutputRate(null)
        assertEquals(listOf<Int?>(10, null), f.engine.outputLimits)
        assertEquals(listOf(true, false), reductions)
        f.close(vm)
    }

    @Test
    fun aResyncTheInstalledSnapshotAlreadyCoversFetchesNothing() {
        val f = TerminalFixture()
        val vm = f.create()
        f.runCurrent()
        f.connection.snapshots.clear()
        f.connection.snapshots.add(snapshot(watermark = 9u, seed = "fresh"))
        val listener = f.service.listeners.single()
        // tmux 3.8: a resumed pane's resync lands just after its fresh seed.
        listener.onResyncRequired(5u)
        f.runCurrent()
        assertEquals(ATTACH_CAPTURES, f.connection.snapshotCalls)
        listener.onResyncRequired(6u)
        f.runCurrent()
        assertEquals(ATTACH_CAPTURES + 1, f.connection.snapshotCalls)
        assertEquals(
            listOf("seed", "fresh"),
            f.engine.replaced.map { it.seedRows.single().decodeToString() },
        )
        listener.onResyncRequired(9u)
        f.runCurrent()
        assertEquals(ATTACH_CAPTURES + 1, f.connection.snapshotCalls)
        // A local queue overflow has no sequence and always refetches.
        listener.onResyncRequired()
        f.runCurrent()
        assertEquals(ATTACH_CAPTURES + 2, f.connection.snapshotCalls)
        assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
        f.close(vm)
    }

    @Test
    fun pendingResyncsMergeIntoOneCoveringTheLatestSequenceAndLocalOverflowWins() {
        val buffer = BoundedInboundBuffer()
        buffer.activate(1)
        buffer.offer(InboundEvent.Resync(1, 4u))
        val retained = buffer.retainedBytes
        buffer.offer(InboundEvent.Resync(1, 7u))
        buffer.offer(InboundEvent.Resync(1, 5u))
        assertEquals(retained, buffer.retainedBytes)
        assertEquals(InboundEvent.Resync(1, 7u), buffer.poll())
        assertNull(buffer.poll())
        buffer.offer(InboundEvent.Resync(1, 7u))
        buffer.offer(InboundEvent.Resync(1))
        buffer.offer(InboundEvent.Resync(1, 9u))
        assertEquals(InboundEvent.Resync(1), buffer.poll())
        assertNull(buffer.poll())
        // A backlog reseed may wait; merged with one core asked for, it may not.
        buffer.offer(InboundEvent.Resync(1, backlog = true))
        buffer.offer(InboundEvent.Resync(1, backlog = true))
        assertEquals(InboundEvent.Resync(1, backlog = true), buffer.poll())
        buffer.offer(InboundEvent.Resync(1, backlog = true))
        buffer.offer(InboundEvent.Resync(1, 3u))
        assertEquals(InboundEvent.Resync(1), buffer.poll())
        // So is an overflow that drops one core asked for.
        buffer.offer(InboundEvent.Resync(1, 3u))
        buffer.offer(delta(sequence = 4u, bytes = ByteArray(EVENT_BYTE_CAPACITY)))
        assertEquals(InboundEvent.Resync(1), buffer.poll())
        assertTrue(InboundEvent.Resync(1, 5u).coveredBy(5u))
        assertFalse(InboundEvent.Resync(1, 6u).coveredBy(5u))
        assertFalse(InboundEvent.Resync(1).coveredBy(5u))
        assertFalse(InboundEvent.Resync(1, 5u).coveredBy(null))
    }

    @Test
    fun inboundQueueMergesContiguousDeltasButPreservesBarriersAndCurrentGeneration() {
        val buffer = BoundedInboundBuffer()
        buffer.activate(1)
        buffer.offer(delta(sequence = 1u, bytes = byteArrayOf(1)))
        buffer.offer(delta(sequence = 2u, bytes = byteArrayOf(2)))
        buffer.offer(InboundEvent.Subscription(1, 3u, 7u, "title"))
        buffer.offer(delta(sequence = 4u, bytes = byteArrayOf(4)))
        buffer.offer(InboundEvent.Resync(1))
        buffer.offer(InboundEvent.Resync(1))
        val retained = buffer.retainedBytes
        buffer.offer(delta(sequence = 9u, bytes = ByteArray(EVENT_BYTE_CAPACITY), generation = 0))
        assertEquals(retained, buffer.retainedBytes)
        val merged = buffer.poll() as InboundEvent.Delta
        assertEquals(2, merged.eventCount)
        assertEquals(2uL, merged.lastSequence)
        assertEquals(InboundEvent.Subscription(1, 3u, 7u, "title"), buffer.poll())
        assertEquals(4uL, (buffer.poll() as InboundEvent.Delta).firstSequence)
        assertEquals(InboundEvent.Resync(1), buffer.poll())
        assertNull(buffer.poll())
        assertEquals(0, buffer.retainedBytes)
        buffer.offer(InboundEvent.Resync(1))
        buffer.activate(2)
        assertEquals(0, buffer.retainedBytes)
        assertNull(buffer.poll())
        buffer.offer(InboundEvent.Closed(1, CloseReason.TRANSPORT_LOST))
        assertNull(buffer.poll())
        buffer.offer(InboundEvent.Closed(2, CloseReason.REMOTE_EXIT))
        assertEquals(InboundEvent.Closed(2, CloseReason.REMOTE_EXIT), buffer.poll())
    }

    @Test
    fun inboundByteAndLogicalEventOverflowReplaceTheQueueWithOneResyncOrClose() {
        for (overflowBytes in listOf(false, true)) {
            val buffer = BoundedInboundBuffer()
            buffer.activate(1)
            if (overflowBytes) {
                buffer.offer(delta(sequence = 1u, bytes = ByteArray(EVENT_BYTE_CAPACITY)))
                assertEquals(EVENT_BYTE_CAPACITY, buffer.retainedBytes)
                buffer.offer(delta(sequence = 2u, bytes = byteArrayOf(1)))
            } else {
                // Merged deltas count all source events, not just deque entries.
                repeat(EVENT_CAPACITY) { buffer.offer(delta(sequence = (it + 1).toULong())) }
                assertEquals(EVENT_CAPACITY, buffer.retainedBytes)
                buffer.offer(delta(sequence = (EVENT_CAPACITY + 1).toULong()))
            }
            assertEquals(16, buffer.retainedBytes)
            assertEquals(InboundEvent.Resync(1, backlog = true), buffer.poll())
            assertNull(buffer.poll())
            repeat(EVENT_CAPACITY) {
                buffer.offer(InboundEvent.Subscription(1, it.toULong(), 7u, "title"))
            }
            val closed = InboundEvent.Closed(1, CloseReason.TRANSPORT_LOST)
            buffer.offer(closed)
            assertEquals(16, buffer.retainedBytes)
            assertEquals(closed, buffer.poll())
            assertNull(buffer.poll())
            assertEquals(0, buffer.retainedBytes)
        }
    }

    @Test
    fun structureEventByteAccountingIncludesOptionalNameAndSummary() {
        val event = StructureEvent(StructureKind.LAYOUT_CHANGE, null, 2u, null, null, "layout")
        val withoutName = InboundEvent.Structure(1, 1u, event)
        val named = InboundEvent.Structure(1, 2u, event.copy(name = "name"))
        assertEquals(64 + 3 * "layout".length, withoutName.retainedBytes)
        assertEquals(withoutName.retainedBytes + 12, named.retainedBytes)
        val buffer = BoundedInboundBuffer()
        buffer.activate(1)
        buffer.offer(withoutName)
        buffer.offer(named)
        assertEquals(withoutName.retainedBytes + named.retainedBytes, buffer.retainedBytes)
        assertEquals(withoutName, buffer.poll())
        assertEquals(named, buffer.poll())
        assertEquals(0, buffer.retainedBytes)
    }

    @Test
    fun closedInboundGenerationCannotPublishOrBeEvictedByLateCallbacks() {
        val buffer = BoundedInboundBuffer()
        buffer.activate(1)
        var publishes = 0
        assertNull(
            buffer.publishIfOpen(0) {
                publishes++
                true
            },
        )
        assertEquals(
            false,
            buffer.publishIfOpen(1) {
                publishes++
                false
            },
        )
        assertEquals(
            true,
            buffer.publishIfOpen(1) {
                publishes++
                true
            },
        )
        val closed = InboundEvent.Closed(1, CloseReason.TRANSPORT_LOST)
        buffer.offer(closed)
        buffer.offer(InboundEvent.Closed(1, CloseReason.REMOTE_EXIT))
        repeat(EVENT_CAPACITY + 1) { buffer.offer(delta((it + 1).toULong(), ByteArray(16))) }
        assertNull(buffer.publishIfOpen(1) { error("closed generation must not publish") })
        assertEquals(closed, buffer.poll())
        assertNull(buffer.poll())
        assertEquals(0, buffer.retainedBytes)
        assertNull(buffer.publishIfOpen(1) { error("polling close cannot reopen its generation") })
        buffer.activate(2)
        assertNull(buffer.publishIfOpen(1) { error("old generation must not publish") })
        buffer.offer(InboundEvent.Closed(1, CloseReason.DETACHED))
        assertEquals(
            true,
            buffer.publishIfOpen(2) {
                publishes++
                true
            },
        )
        assertEquals(3, publishes)
        assertEquals(
            false,
            buffer.publishIfOpen(2) {
                buffer.activate(3)
                true
            },
        )
        assertEquals(true, buffer.publishIfOpen(3) { true })
        assertEquals(
            false,
            buffer.publishIfOpen(3) {
                buffer.offer(InboundEvent.Closed(3, CloseReason.DETACHED))
                true
            },
        )
        assertEquals(InboundEvent.Closed(3, CloseReason.DETACHED), buffer.poll())
    }
}

private val ENABLE = "\u001b[?2004h".encodeToByteArray()
private val DISABLE = "\u001b[?2004l".encodeToByteArray()

private class Resource {
    var closes = 0
        private set

    fun close() {
        closes++
        check(closes == 1) { "resource closed twice" }
    }
}

private fun delta(sequence: ULong, bytes: ByteArray = byteArrayOf(1), generation: Long = 1) =
    InboundEvent.Delta(generation, 1u, sequence, sequence, listOf(bytes), 1)

private inline fun <reified T : Throwable> ownershipExpect(action: () -> Unit): T {
    try {
        action()
    } catch (error: Throwable) {
        if (error is T) return error
        throw error
    }
    throw AssertionError("Expected ${T::class.java.name}")
}
