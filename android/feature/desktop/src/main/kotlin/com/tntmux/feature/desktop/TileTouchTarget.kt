package com.tntmux.feature.desktop

import com.tntmux.core.input.applicationScrollEnabled
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalEngine
import com.tntmux.terminal.gl.TerminalGlDesktopTerminal

/**
 * The focused tile's terminal for touches: its [controller], its focused pane, and its panes as
 * they show. [allowsRemoteInput] is true while the tile is live and interactive;
 * [allowsLocalInspect] is also true while viewing a dismissed stale disconnected frame, enabling
 * local scrollback, selection, and links without sending remote input. When both are false (while
 * switching windows or refreshing), touches only scroll history.
 */
internal class TileTouchTarget(
    val tileId: String,
    val controller: TerminalController,
    val focusedPane: ULong?,
    val panes: Map<ULong, PaneTouchTarget>,
    val allowsRemoteInput: Boolean,
    val allowsLocalInspect: Boolean = allowsRemoteInput,
) {
    /**
     * Whether [other] is the same tile, controller, and panes (their cells, engines, and
     * terminals), still taking the same touches. A touch on it goes on wherever the tile now lies,
     * since fullscreen's strip moves it under the fingers.
     */
    fun sameTerminal(other: TileTouchTarget) =
        tileId == other.tileId && controller === other.controller && shape == other.shape

    private val shape
        get() =
            listOf(allowsRemoteInput, allowsLocalInspect) +
                panes.values.map {
                    listOf(
                        it.id,
                        it.cellWidth,
                        it.cellHeight,
                        it.columns,
                        it.rows,
                        it.engine,
                        it.terminal,
                    )
                }
}

/**
 * A pane of [TileTouchTarget]: where it shows and how much of it, its cells, its engine, and its GL
 * terminal.
 */
internal class PaneTouchTarget(
    val id: ULong,
    val left: Float,
    val top: Float,
    val cellWidth: Float,
    val cellHeight: Float,
    val columns: Int,
    val rows: Int,
    private val shownWidth: Float,
    val shownHeight: Float,
    val engine: TerminalEngine,
    val terminal: TerminalGlDesktopTerminal,
) {
    /**
     * The pane for a touch. One finger is the program's mouse on the focused pane while the pane
     * accepts remote input, shows its live screen, and tracks the mouse, unless [bypassMouse]
     * temporarily yields touches to native text selection.
     */
    fun touchPane(tile: TileTouchTarget, bypassMouse: Boolean = false) =
        TilePane(
            id,
            left,
            top,
            cellWidth,
            cellHeight,
            columns,
            rows,
            tile.allowsRemoteInput &&
                !bypassMouse &&
                applicationScrollEnabled(
                    tile.focusedPane == id,
                    terminal.scrollController.scrollbackPosition == 0,
                    engine.mouseScrollState.mode,
                ),
            shownWidth,
            shownHeight,
        )
}
