package com.tntmux.core.workspace

import com.tntmux.core.model.SavedHost
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.PaneSnapshot

/** Workspace hooks; every call is a cheap hand-off, never I/O on the caller's thread. */
interface WorkspaceEnergy {
    fun foregrounded()

    /** The UI went away; a background period starts only while tiles are open. */
    fun backgrounded(openTiles: Boolean)

    fun recoveryAttempt(host: SavedHost)

    /** `null` is a fresh Live session, `true` a scheduled retry, `false` needs attention. */
    fun recoveryResult(host: SavedHost, retryable: Boolean?)

    /** Exit completed: connections are closed and the app is about to close. */
    fun exited()

    /** A controller's hooks for one tile. */
    fun tile(tileId: String?): TileEnergy

    /** The user touched the desktop. */
    fun userActivity()

    /** The workspace window gained or lost focus (entering, leaving, the shade, recents). */
    fun windowFocus(focused: Boolean)
}

enum class ReseedReason {
    ATTACH,
    RECONNECT,
    VISIBILITY,
    WINDOW_SWITCH,
    SIZE,
    STRUCTURE,
    PANE_EDIT,
    FLOW_CONTROL,
    RESYNC;

    companion object {
        /** A first attach, or one recovering a lost connection. */
        fun attach(reconnecting: Any?) = if (reconnecting != null) RECONNECT else ATTACH
    }
}

/** A fullscreen-set presentation token: a neighbour when it is a tile's only presenter. */
class NeighbourPresentation

/** Bytes of a fresh screen: every installed pane's seed rows and pending deltas. */
fun snapshotBytes(panes: List<PaneSnapshot>): Long = panes.sumOf { pane ->
    pane.seedRows.sumOf { it.size.toLong() } + pane.deltas.size
}

/** One tile's hooks, called by its controller. */
interface TileEnergy {
    /** Output bytes arrived (FFI thread), before any hidden drop. */
    fun output(bytes: Int)

    fun input()

    /** The visibility callback: output wanted or paused. */
    fun visibility(wanted: Boolean, foreground: Boolean)

    fun presentation(presenters: Set<Any>, foreground: Boolean)

    fun partiallyExposed(partial: Boolean)

    /** Shown but not watched: its output is slowed (TileFrameRates). */
    fun reduced(reduced: Boolean)

    fun reseed(reason: ReseedReason, bytes: Long)

    /** A snapshot went Live; [reconnecting] is non-null on the recovery path. */
    fun live(suspended: Boolean, reconnecting: Any?)

    /** The tile's connection closed with [reason]. */
    fun disconnected(reason: CloseReason) {}

    /** The controller closed: its time stops and its recorder leaves after the next fold. */
    fun closed()
}
