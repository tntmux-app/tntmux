package com.tntmux.core.workspace

import com.tntmux.core.model.TerminalGrid

/**
 * What a [TerminalController] asks of the workspace that owns its tile: it saves the tile's choices
 * before the tile acts on them, it schedules the tile's recovery attempts, and it says whether the
 * tile recognizes programs.
 */
interface TileOwner {
    /** Saves the window and pane that the tile shows. */
    suspend fun commitBinding(binding: TerminalBinding)

    /** Saves the grid that the tile asks tmux for. */
    suspend fun commitGrid(grid: TerminalGrid)

    /**
     * Whether Settings › Keyboard › Recognize programs is on. While it's off, no pane of the tile
     * has a plugin ([TerminalController.programs]).
     */
    fun recognizesPrograms(): Boolean

    /**
     * Asks for a recovery attempt, which the owner runs through
     * [TerminalController.recoverAttempt].
     */
    fun requestRecovery()

    /**
     * Tells the owner how an attempt ended: null once live, true for a failure it retries, and
     * false for one that waits for the user.
     */
    fun recoveryEnded(retryable: Boolean?)

    /**
     * Tells the owner that the tile started or stopped wanting output
     * ([TerminalController.wantsOutput]).
     */
    fun outputDemandChanged()
}
