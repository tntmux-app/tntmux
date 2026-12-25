package com.tntmux.core.workspace

import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect

data class TileGridResize(val bounds: TileRect, val grid: TerminalGrid, val fontDp: Float)

/**
 * A later grid change (a text step) changes text size as well as grid, even after a handle anchored
 * the font.
 */
fun SavedTile.withGridIntent(next: TerminalGrid): SavedTile = copy(grid = next)

fun SavedTile.fontDp(): Float? = textSize?.at(grid!!)
