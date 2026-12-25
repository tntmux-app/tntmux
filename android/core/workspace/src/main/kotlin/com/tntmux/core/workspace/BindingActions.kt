package com.tntmux.core.workspace

import com.tntmux.core.input.BindingAction
import com.tntmux.core.model.SavedCollection

/** Actions that go on to the next window or tile, rather than back. */
val FORWARD_ACTIONS = setOf(BindingAction.NEXT_WINDOW, BindingAction.NEXT_TILE)

/**
 * The window after [current] in [windows] ([direction] 1) or before it (-1), around the ends; none
 * with nowhere to go.
 */
fun nextWindow(windows: List<ULong>, current: ULong?, direction: Int): ULong? {
    val index = windows.indexOf(current)
    if (index < 0 || windows.size < 2) return null
    return windows[Math.floorMod(index + direction, windows.size)]
}

/**
 * The desktop's tile after the focused one ([direction] 1) or before it (-1), around the ends, in
 * fullscreen's order (left edge, then top, then id); none without a focused tile or another tile.
 */
fun SavedCollection.nextTile(direction: Int): String? {
    val ids = tilesInOrder().map { it.id }
    val index = ids.indexOf(focusedTileId)
    if (index < 0 || ids.size < 2) return null
    return ids[Math.floorMod(index + direction, ids.size)]
}

/**
 * The pane a split of [window] made, once [frame] shows that window: the lowest-numbered visible
 * pane not in [before]. tmux numbers panes in creation order, so a pane another client or a hook
 * added afterwards is numbered higher.
 */
fun splitPaneFocus(frame: TerminalWindowFrame?, window: ULong, before: Set<ULong>): ULong? =
    frame
        ?.takeIf { it.id == window }
        ?.panes
        ?.map { it.snapshot }
        ?.filter { it.id !in before && it.visible }
        ?.minOfOrNull { it.id }
