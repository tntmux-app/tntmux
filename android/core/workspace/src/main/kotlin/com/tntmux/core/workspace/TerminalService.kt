package com.tntmux.core.workspace

import com.tntmux.core.connections.HostTrustService
import com.tntmux.core.model.SavedHost
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.SessionIdentity
import com.tntmux.ffi.SessionSnapshot
import com.tntmux.ffi.StructureEvent
import com.tntmux.ffi.WindowGrid
import kotlinx.coroutines.flow.StateFlow

/**
 * [previousSequence] is the sequence of the event this listener received before (0 for none): a
 * window lease gets no other window's pane output, so sequences can skip. The defaults describe an
 * unfiltered, contiguous stream. A delta's bytes belong to the listener from the call on: callers
 * pass an array they never touch again (the core's adapters copy or lift a fresh one per delta).
 */
// Only Kotlin implements and calls it, so it has no Java compatibility bridges: no caller would
// reach them.
@JvmDefaultWithoutCompatibility
interface TerminalListener {
    // One-line declarations: a defaulted interface method's compatibility bridge
    // otherwise lands on a line of its own that no Kotlin caller reaches.
    fun onPaneDelta(
        paneId: ULong,
        sequence: ULong,
        bytes: ByteArray,
        previousSequence: ULong = sequence - 1u,
    )

    fun onStructure(sequence: ULong, event: StructureEvent, previousSequence: ULong = sequence - 1u)

    fun onPaneTitle(
        sequence: ULong,
        paneId: ULong,
        title: String,
        previousSequence: ULong = sequence - 1u,
    )

    fun onPaneCommand(
        sequence: ULong,
        paneId: ULong,
        command: PaneCommand,
        previousSequence: ULong = sequence - 1u,
    )

    /**
     * Events were dropped up to [latestSequence]; a snapshot whose watermark already covers it
     * needs no refetch. Null always refetches.
     */
    fun onResyncRequired(latestSequence: ULong? = null)

    fun onClosed(reason: CloseReason)
}

/**
 * The foreground command reported by tmux, whether the pane is in a tmux mode, and the active
 * `pane_mode` name (such as `copy-mode`) when reported.
 */
data class PaneCommand(val command: String, val inMode: Boolean, val mode: String? = null)

/**
 * An edit that renames or ends one of a connection's tmux targets: its own window or pane, or its
 * session. Names are taken literally.
 */
sealed interface TmuxEdit {
    /** tmux's `,`. */
    class RenameWindow(val windowId: ULong, val name: String) : TmuxEdit

    /** tmux's `$`. */
    class RenameSession(val name: String) : TmuxEdit

    /** tmux's `&`: the window's programs end. */
    class KillWindow(val windowId: ULong) : TmuxEdit

    /** tmux's `x`: the pane's program ends; its window goes with its last pane. */
    class KillPane(val paneId: ULong) : TmuxEdit

    /** Every window and program in the session ends, and the connection with it. */
    object KillSession : TmuxEdit
}

interface TerminalConnection {
    suspend fun swapPanes(
        windowId: ULong,
        layoutToken: String,
        sourcePaneId: ULong,
        destinationPaneId: ULong,
    ) {
        error("Pane swapping is unavailable")
    }

    /**
     * Splits a pane of a window, side by side when [beside], else stacked; the new pane stays
     * inactive (tmux's `%`, `"`).
     */
    suspend fun splitPane(windowId: ULong, layoutToken: String, paneId: ULong, beside: Boolean) {
        error("Pane splitting is unavailable")
    }

    /** Zooms a pane of a window to the whole window, or back when it is zoomed (tmux's `z`). */
    suspend fun zoomPane(windowId: ULong, layoutToken: String, paneId: ULong) {
        error("Pane zooming is unavailable")
    }

    /**
     * Renames or kills one of this connection's tmux targets ([TmuxEdit]), done once tmux has taken
     * it.
     */
    suspend fun edit(edit: TmuxEdit) {
        error("Renaming and killing are unavailable")
    }

    /**
     * Claims passive edit ownership of [windowId] without resizing it, so pane and window edits
     * still work while leaving tmux's `window-size` option unchanged.
     */
    suspend fun claimWindow(windowId: ULong)

    suspend fun sizeWindow(windowId: ULong, grid: WindowGrid?, acquire: Boolean): WindowGrid

    suspend fun resizeDivider(windowId: ULong, layoutToken: String, dividerId: UInt, cells: Int) {
        error("Divider resizing is unavailable")
    }

    suspend fun snapshot(): SessionSnapshot

    /**
     * Captures a fresh screen of a flow-control-paused pane while keeping it paused in tmux,
     * returning the updated snapshot without emitting `ResyncRequired`.
     */
    suspend fun refreshPausedPane(paneId: ULong): SessionSnapshot

    /** Per-lease output demand. Resume returns an authoritative, freshly captured baseline. */
    suspend fun setOutputWindow(windowId: ULong?): SessionSnapshot

    /**
     * Keys for [paneId]; a CR after text waits [enterGapMillis] on the server first
     * (docs/program-plugins.md, "Where it plugs in").
     */
    suspend fun sendBytes(
        paneId: ULong,
        bytes: ByteArray,
        enterGapMillis: UInt,
    )

    suspend fun sendPaste(
        paneId: ULong,
        bytes: ByteArray,
        bracketed: Boolean,
    )

    suspend fun enableFlowControl(pauseAfterSeconds: UInt)

    suspend fun continuePane(paneId: ULong)

    /** Cancels tmux's active modes on [paneId] (`copy-mode -q`) and refreshes its mode state. */
    suspend fun exitPaneMode(paneId: ULong)

    /** Skipping a flood ahead: tmux pauses this lease's window until its next snapshot. */
    suspend fun skipOutput() {}

    fun detach()
}

/**
 * The SSH connection check's `true` ended with [exitCode] (null: no exit status), not 0: it retries
 * ([recoversByItself]).
 */
class HostCheckFailed(exitCode: Int?) :
    Exception(
        "The SSH connection check failed (${exitCode?.let { "exit $it" } ?: "no exit status"}).",
    )

interface TerminalService : HostTrustService {
    /** Tailscale sign-in links of connections waiting for one, by host. */
    val signIns: StateFlow<Map<SignInHost, String>>

    suspend fun checkHost(host: SavedHost) {}

    suspend fun openChecked(
        host: SavedHost,
        sessionId: ULong,
        expected: SessionIdentity?,
        listener: TerminalListener,
    ): TerminalConnection

    suspend fun suspendConnections()
}
