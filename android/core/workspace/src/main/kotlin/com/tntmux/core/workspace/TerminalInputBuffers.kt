package com.tntmux.core.workspace

import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.StructureEvent

// Unapplied output past the byte bound reseeds the tile: a fresh capture holds
// all the terminal keeps (1,000 lines of scrollback) and replays far faster
// than parsing that backlog line by line, so a flood skips ahead instead of
// falling further behind. The event bound only guards against tiny events, and
// must outlast a snapshot install during a flood (at 256, each install would
// overflow it and start the next).
const val EVENT_CAPACITY = 4096
const val EVENT_BYTE_CAPACITY = 256 * 1024
private const val INPUT_CAPACITY = 256
const val INPUT_ITEM_BYTE_CAPACITY = 64 * 1024
const val INPUT_BYTE_CAPACITY = 1024 * 1024
const val PASTE_BYTE_CAPACITY = 1024 * 1024

sealed class PendingInput(
    open val generation: Long,
    open val paneId: ULong,
)

class PendingKeyInput(
    override val generation: Long,
    override val paneId: ULong,
    source: ByteArray,
) : PendingInput(generation, paneId) {
    private val chunks = ArrayDeque<ByteArray>().apply { add(source.copyOf()) }
    var retainedBytes: Int = source.size
        private set

    fun append(source: ByteArray): Boolean {
        if (retainedBytes.toLong() + source.size > INPUT_ITEM_BYTE_CAPACITY) return false
        chunks.addLast(source.copyOf())
        retainedBytes += source.size
        return true
    }

    fun payload(): ByteArray {
        if (chunks.size == 1) return chunks.first()
        val joined = ByteArray(retainedBytes)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(joined, offset)
            offset += chunk.size
        }
        return joined
    }
}

class PendingPasteInput(
    override val generation: Long,
    override val paneId: ULong,
    source: ByteArray,
    val bracketed: Boolean,
) : PendingInput(generation, paneId) {
    val payload: ByteArray = source.copyOf()
    val retainedBytes: Int = payload.size
}

class PendingMouseRelease(
    override val generation: Long,
    override val paneId: ULong,
    source: ByteArray,
) : PendingInput(generation, paneId) {
    val payload = source.copyOf()
    val retainedBytes: Int = payload.size
}

class BoundedInputBuffer {
    private val events = ArrayDeque<PendingInput>()
    private var keyBytes = 0
    private var pasteBytes = 0
    private var inFlight: PendingInput? = null

    val retainedBytes: Int
        @Synchronized get() = keyBytes + pasteBytes

    @Synchronized
    fun offer(
        generation: Long,
        paneId: ULong,
        source: ByteArray,
    ): Boolean {
        if (source.size > INPUT_ITEM_BYTE_CAPACITY) return false
        if (keyBytes.toLong() + source.size > INPUT_BYTE_CAPACITY) return false
        val last = events.lastOrNull() as? PendingKeyInput
        if (
            last != null &&
                last.generation == generation &&
                last.paneId == paneId &&
                last.append(source)
        ) {
            keyBytes += source.size
            return true
        }
        if (events.size >= INPUT_CAPACITY) return false
        events.addLast(PendingKeyInput(generation, paneId, source))
        keyBytes += source.size
        return true
    }

    @Synchronized
    fun offerPaste(
        generation: Long,
        paneId: ULong,
        source: ByteArray,
        bracketed: Boolean,
    ): Boolean {
        if (source.isEmpty() || source.size > PASTE_BYTE_CAPACITY) return false
        if (pasteBytes.toLong() + source.size > PASTE_BYTE_CAPACITY) return false
        if (events.size >= INPUT_CAPACITY) return false
        events.addLast(PendingPasteInput(generation, paneId, source, bracketed))
        pasteBytes += source.size
        return true
    }

    @Synchronized
    fun offerMouseRelease(generation: Long, paneId: ULong, source: ByteArray): Boolean {
        if (
            source.isEmpty() ||
                source.size > INPUT_ITEM_BYTE_CAPACITY ||
                keyBytes.toLong() + source.size > INPUT_BYTE_CAPACITY ||
                events.size >= INPUT_CAPACITY
        )
            return false
        events.addLast(PendingMouseRelease(generation, paneId, source))
        keyBytes += source.size
        return true
    }

    @Synchronized
    fun poll(): PendingInput? {
        check(inFlight == null) { "terminal input already in flight" }
        val event = events.removeFirstOrNull() ?: return null
        inFlight = event
        return event
    }

    @Synchronized
    fun release(event: PendingInput) {
        check(inFlight === event) { "released terminal input is not in flight" }
        inFlight = null
        releaseBytes(event)
    }

    @Synchronized
    fun clear() {
        events.forEach(::releaseBytes)
        events.clear()
    }

    @Synchronized
    fun clearForFocus() {
        val discarded = events.filterNot { it is PendingMouseRelease }
        discarded.forEach {
            events.remove(it)
            releaseBytes(it)
        }
    }

    private fun releaseBytes(event: PendingInput) {
        when (event) {
            is PendingKeyInput -> keyBytes -= event.retainedBytes
            is PendingMouseRelease -> keyBytes -= event.retainedBytes
            is PendingPasteInput -> pasteBytes -= event.retainedBytes
        }
        check(keyBytes >= 0 && pasteBytes >= 0) { "terminal input accounting underflow" }
    }
}

sealed interface InboundEvent {
    val generation: Long

    data class Delta(
        override val generation: Long,
        val paneId: ULong,
        val firstSequence: ULong,
        val lastSequence: ULong,
        val chunks: List<ByteArray>,
        override val eventCount: Int,
        /** The sequence delivered before [firstSequence]. */
        val previousSequence: ULong = firstSequence - 1u,
    ) : InboundEvent {
        override val retainedBytes: Int = chunks.sumOf(ByteArray::size)

        fun canMerge(next: Delta): Boolean =
            generation == next.generation &&
                paneId == next.paneId &&
                lastSequence != ULong.MAX_VALUE &&
                next.firstSequence == lastSequence + 1u

        fun merge(next: Delta): Delta =
            copy(
                lastSequence = next.lastSequence,
                chunks = chunks + next.chunks,
                eventCount = eventCount + next.eventCount,
            )
    }

    data class Structure(
        override val generation: Long,
        val sequence: ULong,
        val event: StructureEvent,
        val previousSequence: ULong = sequence - 1u,
    ) : InboundEvent {
        override val retainedBytes: Int =
            (64L + 3L * (event.name?.length ?: 0) + 3L * event.summary.length)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
        override val eventCount: Int = 1
    }

    data class Subscription(
        override val generation: Long,
        val sequence: ULong,
        val paneId: ULong,
        val title: String? = null,
        val previousSequence: ULong = sequence - 1u,
        val command: PaneCommand? = null,
    ) : InboundEvent {
        override val retainedBytes: Int =
            (32L + 3L * (title?.length ?: 0) + (command?.command?.length ?: 0))
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
        override val eventCount: Int = 1
    }

    /**
     * Events were dropped up to [latestSequence]; null, a local overflow, always refetches.
     * [backlog]: only this tile's own inbound bound overflowed, so the reseed may wait.
     */
    data class Resync(
        override val generation: Long,
        private val latestSequence: ULong? = null,
        val backlog: Boolean = false,
    ) : InboundEvent {
        override val retainedBytes: Int = 16
        override val eventCount: Int = 1

        fun coveredBy(watermark: ULong?): Boolean =
            latestSequence != null && watermark != null && latestSequence <= watermark

        /** Two pending resyncs become one that covers both. */
        fun merge(other: Resync): Resync =
            Resync(
                generation,
                if (latestSequence == null || other.latestSequence == null) null
                else maxOf(latestSequence, other.latestSequence),
                backlog && other.backlog,
            )
    }

    data class Closed(
        override val generation: Long,
        val reason: CloseReason,
    ) : InboundEvent {
        override val retainedBytes: Int = 16
        override val eventCount: Int = 1
    }

    val retainedBytes: Int
    val eventCount: Int
}

class BoundedInboundBuffer {
    private val events = ArrayDeque<InboundEvent>()
    private var bytes = 0
    private var eventCount = 0
    private var activeGeneration = Long.MIN_VALUE
    private var closed = false

    val retainedBytes: Int
        @Synchronized get() = bytes

    @Synchronized
    fun offer(event: InboundEvent) {
        // Reject stale callback tails before they can consume capacity or
        // evict a current-generation delta/close event.
        if (event.generation != activeGeneration || closed) return
        if (event is InboundEvent.Closed) closed = true
        val nextBytes = bytes.toLong() + event.retainedBytes
        val nextCount = eventCount.toLong() + event.eventCount
        if (nextBytes > EVENT_BYTE_CAPACITY || nextCount > EVENT_CAPACITY) {
            // A resync core asked for stays immediate, though the overflow drops it.
            val coreAsked = (events + event).any { it is InboundEvent.Resync && !it.backlog }
            events.clear()
            bytes = 0
            eventCount = 0
            add(
                if (event is InboundEvent.Closed) {
                    event
                } else {
                    InboundEvent.Resync(event.generation, backlog = !coreAsked)
                },
            )
            return
        }
        val last = events.lastOrNull()
        if (last is InboundEvent.Delta && event is InboundEvent.Delta && last.canMerge(event)) {
            events.removeLast()
            bytes -= last.retainedBytes
            eventCount -= last.eventCount
            add(last.merge(event))
        } else if (event !is InboundEvent.Resync) {
            add(event)
        } else {
            val pending = events.indexOfFirst { it is InboundEvent.Resync }
            if (pending < 0) add(event)
            else events[pending] = (events[pending] as InboundEvent.Resync).merge(event)
        }
    }

    @Synchronized
    fun poll(): InboundEvent? {
        val event = events.removeFirstOrNull() ?: return null
        bytes -= event.retainedBytes
        eventCount -= event.eventCount
        return event
    }

    /** Null means unattempted; false means consumed but rejected or no longer open. */
    @Synchronized
    fun publishIfOpen(generation: Long, publish: () -> Boolean): Boolean? {
        if (generation != activeGeneration || closed) return null
        val accepted = publish()
        // Synchronized monitors are reentrant: inline presentation observers
        // can close/replace the route during the engine's StateFlow publication.
        // That baseline is consumed, but must not resurrect old live metadata.
        return accepted && generation == activeGeneration && !closed
    }

    @Synchronized
    fun activate(generation: Long) {
        events.clear()
        bytes = 0
        eventCount = 0
        activeGeneration = generation
        closed = false
    }

    private fun add(event: InboundEvent) {
        events.addLast(event)
        bytes += event.retainedBytes
        eventCount += event.eventCount
    }
}
