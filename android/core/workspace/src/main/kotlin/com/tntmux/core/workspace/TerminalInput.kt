package com.tntmux.core.workspace

import com.tntmux.core.connections.recoversByItself
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel

/**
 * A tile's input: the keys, pastes, and mouse reports it queues for its panes, and the worker that
 * sends each one, in order, on the connection it was queued for. [buffer] holds what's queued,
 * [route] says where input goes now, and [energy] counts each time the worker wakes.
 */
internal class TerminalInput(
    private val energy: TileEnergy,
    private val buffer: BoundedInputBuffer,
    private val route: Route,
) {
    /** Where a tile's input goes now, as its controller knows it. */
    interface Route {
        /** Whether the tile is live and its route is open. */
        val live: Boolean

        /** Whether a pane edit or a window switch is under way, which takes no keys or text. */
        val editing: Boolean

        /** Whether the tile's output is suspended, which sends nothing but a mouse release. */
        val outputSuspended: Boolean

        /** The generation of the tile's connection, which each queued input carries. */
        val generation: Long

        /** The connection that sends the current generation's input. */
        val connection: TerminalConnection?

        /** The pane that takes keys, text, and mouse presses. */
        val focusedPane: ULong?

        /** Whether the tile's frame shows [pane]. */
        fun shows(pane: ULong): Boolean

        /** How long [pane]'s program needs after each Enter, in milliseconds. */
        fun enterGapMillis(pane: ULong): Int

        /** Notifies the controller that user input reached [pane]. */
        fun onInputSent(pane: ULong)

        /**
         * Fails [connection], of [generation], with [message]. A [retryable] failure recovers by
         * itself.
         */
        fun fail(
            generation: Long,
            connection: TerminalConnection,
            message: String,
            retryable: Boolean,
        )
    }

    private val signal = Channel<Unit>(Channel.CONFLATED)

    /** Whether the tile takes keys and text now. */
    val takesInput: Boolean
        get() = !route.outputSuspended && route.live && !route.editing

    /**
     * Queues the [bytes] that the focused pane's engine encoded. A full queue fails the connection,
     * since the keys it drops would garble what the pane gets.
     */
    fun offerKeys(bytes: ByteArray) {
        if (!takesInput || bytes.isEmpty()) return
        val pane = route.focusedPane ?: return
        if (!buffer.offer(route.generation, pane, bytes)) {
            val active = route.connection ?: return
            buffer.clear()
            route.fail(route.generation, active, "Terminal input queue is full.", false)
            return
        }
        signal.trySend(Unit)
    }

    /**
     * Queues [text] for the focused pane, as a [bracketed] paste or as typed keys. Returns whether
     * it queued the text, or why not.
     */
    fun offerText(text: String?, bracketed: Boolean): PasteRequestResult {
        if (!takesInput) return PasteRequestResult.NOT_LIVE
        if (text.isNullOrEmpty()) return PasteRequestResult.NO_TEXT
        // UTF-8 is never shorter than its UTF-16 code-unit count. Reject a
        // clearly oversized clip before allocating its encoded representation.
        if (text.length > PASTE_BYTE_CAPACITY) return PasteRequestResult.TOO_LARGE
        val bytes = text.encodeToByteArray()
        if (bytes.size > PASTE_BYTE_CAPACITY) return PasteRequestResult.TOO_LARGE
        val pane = route.focusedPane ?: return PasteRequestResult.NOT_LIVE
        if (!buffer.offerPaste(route.generation, pane, bytes, bracketed)) {
            return PasteRequestResult.BUSY
        }
        signal.trySend(Unit)
        return PasteRequestResult.QUEUED
    }

    /**
     * Queues a mouse report's [bytes] for [target], if the tile still shows it in [generation]. A
     * press or a drag goes only to the focused pane, while the tile takes input. A [release] goes
     * to any pane it shows, so a pane that a press reached always hears it end. Returns whether it
     * queued the report. A full queue also fails the connection.
     */
    fun offerMouse(target: ULong, generation: Long, bytes: ByteArray, release: Boolean): Boolean {
        if (!route.live || generation != route.generation || bytes.isEmpty()) return false
        if (!release && (!takesInput || target != route.focusedPane)) return false
        if (!route.shows(target)) return false
        val accepted =
            if (release) buffer.offerMouseRelease(generation, target, bytes)
            else buffer.offer(generation, target, bytes)
        if (!accepted) {
            route.connection?.let {
                route.fail(generation, it, "Terminal input queue is full.", false)
            }
            return false
        }
        signal.trySend(Unit)
        return true
    }

    /** Drops everything queued. */
    fun clear() = buffer.clear()

    /** Drops everything queued but mouse releases, which end what a press began. */
    fun clearForFocus() = buffer.clearForFocus()

    /** Stops [consume] once it has sent what it holds. */
    fun close() {
        signal.close()
    }

    /** Sends what the tile queues, until [close]. */
    suspend fun consume() {
        for (ignored in signal) {
            energy.input()
            while (true) {
                val pending = buffer.poll() ?: break
                try {
                    send(pending)
                } finally {
                    buffer.release(pending)
                }
            }
        }
    }

    private suspend fun send(pending: PendingInput) {
        val release = pending is PendingMouseRelease
        if (route.outputSuspended && !release) return
        if (
            pending.generation != route.generation ||
                (pending.paneId != route.focusedPane && !release)
        )
            return
        val active = route.connection ?: return
        try {
            when (pending) {
                is PendingKeyInput ->
                    active.sendBytes(
                        pending.paneId,
                        pending.payload(),
                        route.enterGapMillis(pending.paneId).toUInt(),
                    )
                is PendingMouseRelease -> active.sendBytes(pending.paneId, pending.payload, 0u)
                is PendingPasteInput ->
                    active.sendPaste(pending.paneId, pending.payload, pending.bracketed)
            }
            if (!release) route.onInputSent(pending.paneId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            route.fail(
                pending.generation,
                active,
                "Terminal input could not be sent.",
                recoversByItself(error),
            )
        }
    }
}
