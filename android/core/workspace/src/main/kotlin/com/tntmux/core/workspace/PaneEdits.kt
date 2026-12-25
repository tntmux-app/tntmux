package com.tntmux.core.workspace

import com.tntmux.ffi.TntmuxException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * A tile's pane edits: the mode that its touch edits are in, and each resize, swap, split, or zoom
 * of its window's panes, one at a time, refreshed once tmux has run it. Each edit runs in [tasks],
 * and [tile] says what pane edits need of the tile.
 */
internal class PaneEdits(private val tasks: CoroutineScope, private val tile: Tile) {
    /** What pane edits read of their tile, and ask of it, as the tile's controller knows it. */
    interface Tile {
        /** Whether the tile is Live. */
        val live: Boolean

        /** Whether the tile has a snapshot installed. */
        val snapshotInstalled: Boolean

        /** Whether the tile's output is suspended, as it is while the tile is hidden. */
        val outputSuspended: Boolean

        /** Whether the tile's grid waits to be sent. */
        val resizing: Boolean

        /** Whether a window switch is pending. */
        val switchingWindow: Boolean

        /** The window that the tile shows. */
        val frame: TerminalWindowFrame?

        /** The tile's focused pane. */
        val focusedPane: ULong?

        /** The generation of the tile's connection. */
        val generation: Long

        /** The tile's connection, or null while it has none. */
        val connection: TerminalConnection?

        /** Whether [connection], of [generation], is still the tile's, on an open route. */
        fun isCurrentConnection(generation: Long, connection: TerminalConnection): Boolean

        /** Focuses [pane]. */
        fun focusPane(pane: ULong)

        /** Runs [block] as one of the tile's window requests, which run one at a time. */
        suspend fun <T> withWindowRequest(block: suspend () -> T): T

        /** Reseeds the tile in [generation] after a pane edit, under its event lock. */
        suspend fun refresh(generation: Long)

        /** Sends a fit that sizing deferred while the tile wasn't Live or was editing panes. */
        fun sendDeferredFit()

        /** Drops the tile's queued input, but mouse releases. */
        fun clearForFocus()
    }

    private val mutableMode = MutableStateFlow(PaneEditMode.NONE)

    /** The mode that the tile's touch edits are in. */
    val mode: StateFlow<PaneEditMode> = mutableMode

    private val mutableUpdate = MutableStateFlow(GridUpdateState())

    /** Whether a pane edit waits for tmux, and why the last one failed. */
    val update: StateFlow<GridUpdateState> = mutableUpdate

    /**
     * Whether [mode] (resizing or rearranging panes) could start now: live and reconciled, nothing
     * pending, and a divider to move or two panes to swap.
     */
    fun canEdit(mode: PaneEditMode): Boolean {
        val frame = tile.frame ?: return false
        return tile.live &&
            tile.snapshotInstalled &&
            !tile.resizing &&
            !update.value.pending &&
            !tile.switchingWindow &&
            when (mode) {
                PaneEditMode.RESIZE -> frame.dividers.any { it.available }
                else -> frame.panes.count { it.snapshot.visible } >= 2
            }
    }

    /**
     * Puts the tile's touch edits in [mode] when it could start now, or ends them. Entering a mode
     * drops queued input, and ending one sends a fit deferred meanwhile.
     */
    fun setMode(mode: PaneEditMode) {
        if (mode != PaneEditMode.NONE && !canEdit(mode)) return
        mutableMode.value = mode
        if (mode != PaneEditMode.NONE) tile.clearForFocus() else tile.sendDeferredFit()
    }

    /** Ends the mode, and forgets a pending edit and the last failure, for a new generation. */
    fun reset() {
        mutableMode.value = PaneEditMode.NONE
        mutableUpdate.value = GridUpdateState()
    }

    /** Moves [divider] of [expected] by [cells], in resize mode. */
    fun resizeDivider(expected: TerminalWindowFrame, divider: UInt, cells: Int) {
        if (cells == 0 || expected.dividers.none { it.id == divider && it.available }) return
        editPanes(expected, PaneEditMode.RESIZE, "Pane resize failed") {
            it.resizeDivider(expected.id, expected.layoutToken, divider, cells)
        }
    }

    /** Swaps the visible panes [source] and [destination] of [expected], in rearrange mode. */
    fun swapPanes(expected: TerminalWindowFrame, source: ULong, destination: ULong) {
        if (
            source == destination ||
                !listOf(source, destination).all { id ->
                    expected.panes.any { it.snapshot.id == id && it.snapshot.visible }
                }
        )
            return
        editPanes(expected, PaneEditMode.REARRANGE, "Pane swap failed") {
            it.swapPanes(expected.id, expected.layoutToken, source, destination)
        }
    }

    /**
     * Splits the focused pane (a bound action), side by side when [beside]; the new pane takes
     * focus once it shows.
     */
    fun splitPane(beside: Boolean) =
        editFocusedPane("Pane split failed", true) { connection, window, pane ->
            connection.splitPane(window.id, window.layoutToken, pane, beside)
        }

    /** Zooms the focused pane to the whole window, or back (a bound action). */
    fun zoomPane() =
        editFocusedPane("Pane zoom failed", false) { connection, window, pane ->
            connection.zoomPane(window.id, window.layoutToken, pane)
        }

    /**
     * A bound action's edit of the focused pane in the window as it shows; a split's new pane takes
     * focus when [focusNew].
     */
    private fun editFocusedPane(
        failure: String,
        focusNew: Boolean,
        operation: suspend (TerminalConnection, TerminalWindowFrame, ULong) -> Unit,
    ) {
        val expected = tile.frame ?: return
        val pane = tile.focusedPane ?: return
        val before = expected.panes.map { it.snapshot.id }.toSet()
        editPanes(
            expected,
            PaneEditMode.NONE,
            failure,
            after = {
                if (focusNew) splitPaneFocus(tile.frame, expected.id, before)?.let(tile::focusPane)
            },
        ) {
            operation(it, expected, pane)
        }
    }

    /**
     * A pane edit in [mode] (none for a bound action's split or zoom) on [expected], refreshed
     * afterwards, and [after] once refreshed when it succeeded.
     */
    private fun editPanes(
        expected: TerminalWindowFrame,
        mode: PaneEditMode,
        failure: String,
        after: () -> Unit = {},
        operation: suspend (TerminalConnection) -> Unit,
    ) {
        // (A bound action's split or zoom never edits a window being switched away from.)
        // (Nor one on a hidden tile, whose window tmux's other clients size: the core refuses its
        // edits.)
        if (
            mutableMode.value != mode ||
                !tile.live ||
                !tile.snapshotInstalled ||
                tile.outputSuspended ||
                tile.resizing ||
                update.value.pending ||
                tile.switchingWindow ||
                tile.frame != expected
        )
            return
        val active = tile.connection ?: return
        val requestedGeneration = tile.generation
        mutableUpdate.value = GridUpdateState(pending = true)
        tasks.launch {
            try {
                if (
                    !tile.isCurrentConnection(requestedGeneration, active) ||
                        mutableMode.value != mode ||
                        !tile.snapshotInstalled ||
                        tile.frame != expected
                )
                    return@launch
                // A hide meanwhile gives the window back first: the edit is dropped, as one asked
                // while hidden is.
                val hidden = tile.withWindowRequest {
                    tile.outputSuspended.also { hidden -> if (!hidden) operation(active) }
                }
                if (hidden) return@launch
                if (tile.isCurrentConnection(requestedGeneration, active)) {
                    tile.refresh(requestedGeneration)
                    mutableUpdate.value = GridUpdateState()
                    after()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (tile.isCurrentConnection(requestedGeneration, active)) {
                    mutableUpdate.value =
                        GridUpdateState(
                            error =
                                if (error is TntmuxException) tmuxEditFailure(error)
                                else error.message ?: failure,
                        )
                    // The command may already have applied. Refresh, never replay it.
                    tile.refresh(requestedGeneration)
                }
            } finally {
                if (requestedGeneration == tile.generation && mutableUpdate.value.pending)
                    mutableUpdate.value = GridUpdateState()
                tile.sendDeferredFit()
            }
        }
    }
}
