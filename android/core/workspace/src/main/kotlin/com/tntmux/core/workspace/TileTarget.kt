package com.tntmux.core.workspace

import com.tntmux.core.model.TerminalGrid
import com.tntmux.ffi.SessionIdentity

/**
 * The tmux target a tile opens, as its collection saved it: the session's [identity], the
 * [windowId] and [paneId] it shows, once it has chosen them, and the [grid] it asks tmux for, once
 * it has saved one. A snapshot without [identity] fails the tile, as a session that has gone.
 */
class TileTarget(
    val identity: SessionIdentity,
    val windowId: ULong?,
    val paneId: ULong?,
    val grid: TerminalGrid?,
)
