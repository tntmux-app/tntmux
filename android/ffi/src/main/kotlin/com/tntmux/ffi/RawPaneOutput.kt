package com.tntmux.ffi

import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.CallbackThreadInitializer
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Routes a session's raw pane output (see [RawPaneOutput]) to its listener. */
interface PaneOutputLeases {
    /**
     * A lease token sending [core]'s pane output for one session to [listener], or 0 when [core]
     * has no raw output.
     */
    fun bind(core: TntmuxCore, listener: EventListener): ULong

    /** Ends [lease]: later deliveries for it are dropped. 0 is no lease. */
    fun release(lease: ULong)
}

/**
 * Pane output without uniffi's callback marshalling (docs/rendering.md, "Output across the FFI";
 * the core side is crates/tntmux-ffi/src/raw_output.rs). For each pane delta uniffi's callback
 * interface has JNA build a `Structure` by reflection and then lifts the bytes; here the core calls
 * one C function with fixed-width integers and a borrowed byte range.
 *
 * - One JNA callback serves every core of the process and lives as long as it does, so its address
 *   can never dangle. Its thread initializer, set before JNA creates its native entry point, keeps
 *   the core's threads attached as [keepCallbackThreadsAttached] does for the uniffi tables.
 * - [register] gives a core the address, before it opens any session.
 * - [bind] gives each session a token, process-wide, increasing, never reused, so a late delivery
 *   for a released lease can't reach a newer session's listener: it finds no listener and is
 *   dropped.
 * - The callback copies the bytes before returning and keeps no pointer. A listener that throws
 *   gets a resync request for that delta instead of losing it silently (unless the request throws
 *   too; nothing ever unwinds into the core).
 * - Only this object may register: the core calls whatever address it is given
 *   (scripts/ci/unsafe_policy.py enforces it).
 */
object RawPaneOutput : PaneOutputLeases {
    private val listeners = ConcurrentHashMap<Long, EventListener>()
    private val tokens = AtomicLong()
    private val registered: MutableSet<TntmuxCore> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<TntmuxCore, Boolean>()))

    /**
     * The C signature raw_output.rs calls: lease, pane, sequence, previous sequence, data, length.
     */
    internal interface Delivery : Callback {
        fun invoke(
            lease: Long,
            pane: Long,
            sequence: Long,
            previous: Long,
            data: Pointer?,
            length: Long,
        )
    }

    private val delivery =
        object : Delivery {
            override fun invoke(
                lease: Long,
                pane: Long,
                sequence: Long,
                previous: Long,
                data: Pointer?,
                length: Long,
            ) {
                val listener = listeners[lease] ?: return
                try {
                    val bytes =
                        if (length == 0L || data == null) ByteArray(0)
                        else data.getByteArray(0, Math.toIntExact(length))
                    listener.onPaneDelta(
                        pane.toULong(),
                        sequence.toULong(),
                        bytes,
                        previous.toULong(),
                    )
                } catch (error: Throwable) {
                    runCatching { listener.onResyncRequired(sequence.toULong()) }
                }
            }
        }

    private val address: Long by lazy {
        Native.setCallbackThreadInitializer(
            delivery,
            CallbackThreadInitializer(true, false, "tntmux-core"),
        )
        Pointer.nativeValue(CallbackReference.getFunctionPointer(delivery))
    }

    /** Sends [core]'s leased sessions' pane output here. Call once, before it opens any session. */
    fun register(core: TntmuxCore) {
        core.registerRawOutput(address.toULong())
        registered += core
    }

    override fun bind(core: TntmuxCore, listener: EventListener): ULong {
        if (core !in registered) return 0u
        val token = tokens.incrementAndGet()
        listeners[token] = listener
        return token.toULong()
    }

    override fun release(lease: ULong) {
        if (lease != 0uL) listeners.remove(lease.toLong())
    }
}
