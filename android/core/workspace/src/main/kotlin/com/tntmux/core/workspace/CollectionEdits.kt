package com.tntmux.core.workspace

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.MAX_SESSION_COLORS
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionBarColor
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.model.raised
import com.tntmux.core.model.rememberedName
import com.tntmux.core.model.withTileBounds

// The collection's edits, each a whole new collection, or an exception for an edit it refuses.
// CollectionCoordinator saves each one under its mutex, and keeps admission, ordering, Exit, and
// the live terminals' checks.

/** [tileId]'s title prefix; blank clears it. */
internal fun SavedCollection.withLabel(tileId: String, label: String): SavedCollection {
    require(tiles.any { it.id == tileId }) { TILE_CLOSED }
    return editTile(tileId) { it.copy(label = label.trim().ifEmpty { null }) }
}

/** [tileId]'s own title bar color, [hex]; null goes back to its session's or connection's. */
internal fun SavedCollection.withTileColor(tileId: String, hex: String?): SavedCollection {
    require(tiles.any { it.id == tileId }) { TILE_CLOSED }
    return editTile(tileId) { it.copy(barColor = hex) }
}

/** The session colors other than the one of [hostId]'s session [name]. */
internal fun SavedCollection.sessionColorsExcept(hostId: String, name: String) =
    sessionColors.filterNot {
        it.hostId == hostId && it.session == name
    }

/**
 * The title bar color [hex] of [tileId]'s tmux session, [name] on the host with [hostId], for each
 * of its tiles, which remember that name; null clears it. Given the saved hosts' IDs, [known], a
 * removed host's colors make room. Once [MAX_SESSION_COLORS] are saved, a new one is refused.
 */
internal fun SavedCollection.withSessionColor(
    tileId: String,
    hostId: String,
    name: String,
    hex: String?,
    known: Set<String>?,
): SavedCollection {
    val kept = sessionColorsExcept(hostId, name).filter { known == null || it.hostId in known }
    require(hex == null || kept.size < MAX_SESSION_COLORS) {
        "Too many session colors. Clear one first."
    }
    val ids = sessionTileIds(tileId)
    return copy(
        tiles = tiles.map { if (it.id in ids) it.copy(sessionName = name) else it },
        sessionColors = kept + listOfNotNull(hex?.let { SessionBarColor(hostId, name, it) }),
    )
}

/**
 * After tmux renamed a session from [from] to [to]: its tiles, [tileIds], remember the new name,
 * and its title bar color moves with it, replacing any a session of that name had. With none of
 * those tiles left, nothing changes.
 */
internal fun SavedCollection.withSessionRenamed(
    tileIds: Set<String>,
    from: String,
    to: String,
): SavedCollection {
    val hostId = tiles.firstOrNull { it.id in tileIds }?.hostId ?: return this
    val old = rememberedName(from)
    val new = rememberedName(to)
    val color = sessionColors.colorOf(hostId, from)
    return copy(
        tiles = tiles.map { if (it.id in tileIds) it.copy(sessionName = new) else it },
        sessionColors =
            sessionColors.filterNot {
                it.hostId == hostId && (it.session == old || it.session == new)
            } +
                listOfNotNull(
                    new?.let { name -> color?.let { SessionBarColor(hostId, name, it) } },
                ),
    )
}

/** [tileId] at [bounds], with every tile placed, and optionally the desktop's [viewport]. */
internal fun SavedCollection.withBounds(
    tileId: String,
    bounds: TileRect,
    viewport: DesktopViewport?,
): SavedCollection =
    withTileBounds().let { placed ->
        require(placed.tiles.any { it.id == tileId }) { "Tile closed" }
        placed
            .editTile(tileId) { it.copy(bounds = bounds) }
            .let { if (viewport == null) it else it.copy(viewport = viewport) }
    }

/**
 * A resize handle's result: [tileId], still at [expectedBounds], at [bounds], with [resize]'s grid
 * and text size, or with no text size for a resize that keeps the grid.
 */
internal fun SavedCollection.withResize(
    tileId: String,
    expectedBounds: TileRect,
    bounds: TileRect,
    resize: TileGridResize?,
): SavedCollection =
    withTileBounds().let { placed ->
        check(placed.tiles.first { it.id == tileId }.bounds == expectedBounds) {
            "Tile changed during resizing. Try again."
        }
        placed.editTile(tileId) {
            it.copy(
                bounds = bounds,
                grid = resize?.grid ?: it.grid,
                textSize = resize?.let { value -> TileTextSize(value.fontDp, value.grid) },
            )
        }
    }

/** Scale mode's result: [tileId], still at [expectedBounds], with [grid] and no text size. */
internal fun SavedCollection.withScaledGrid(
    tileId: String,
    expectedBounds: TileRect,
    grid: TerminalGrid,
): SavedCollection =
    withTileBounds().let { placed ->
        check(placed.tiles.first { it.id == tileId }.bounds == expectedBounds) {
            "Tile changed during resizing. Try again."
        }
        placed.editTile(tileId) { it.copy(grid = grid, textSize = null) }
    }

/** The desktop's camera, [viewport]; [restoreDesktop] also leaves fullscreen. */
internal fun SavedCollection.withViewport(
    viewport: DesktopViewport,
    restoreDesktop: Boolean,
): SavedCollection =
    withTileBounds()
        .copy(
            viewport = viewport,
            fullscreenTileId = fullscreenTileId.takeUnless { restoreDesktop },
        )

/** [tileId] in fullscreen, raised and focused; null leaves fullscreen. */
internal fun SavedCollection.withFullscreen(tileId: String?): SavedCollection =
    if (tileId == null) copy(fullscreenTileId = null)
    else raised(tileId).copy(fullscreenTileId = tileId)

/**
 * Choosing a window that [tileId] already shows: the tile raised and focused. In fullscreen,
 * fullscreen moves to that tile.
 */
internal fun SavedCollection.withWindowOwnerShown(tileId: String): SavedCollection =
    raised(tileId).copy(fullscreenTileId = tileId.takeIf { fullscreenTileId != null })

/** Without [tileIds], and with neither focus nor fullscreen on one of them. */
internal fun SavedCollection.withoutTiles(tileIds: Set<String>): SavedCollection =
    withTileBounds().let { placed ->
        placed.copy(
            tiles = placed.tiles.filterNot { it.id in tileIds },
            focusedTileId = focusedTileId?.takeUnless { it in tileIds },
            fullscreenTileId = fullscreenTileId?.takeUnless { it in tileIds },
        )
    }

/**
 * A selected session's [tile], in place of any tile with its ID: the tile focused and out of
 * fullscreen, and the workspace set to resume.
 */
internal fun SavedCollection.withOpened(tile: SavedTile): SavedCollection =
    copy(
            tiles = tiles.filterNot { it.id == tile.id } + tile,
            focusedTileId = tile.id,
            autoResume = true,
            fullscreenTileId = null,
        )
        .withTileBounds()

/**
 * A new tile, [id], for another window of this tile's session: [windowId], named [windowName]. It
 * has none of this tile's own place, size, label, or color: its session's or its connection's color
 * covers it.
 */
internal fun SavedTile.forWindow(
    id: String,
    windowId: ULong,
    windowName: String?,
): SavedTile =
    copy(
        id = id,
        windowId = windowId,
        paneId = null,
        grid = null,
        bounds = null,
        textSize = null,
        windowName = rememberedName(windowName),
        label = null,
        barColor = null,
    )

/** With [tile] added for another window, focused and out of fullscreen. */
internal fun SavedCollection.withWindowTile(tile: SavedTile): SavedCollection =
    withTileBounds().let { placed ->
        placed
            .copy(tiles = placed.tiles + tile, focusedTileId = tile.id, fullscreenTileId = null)
            .withTileBounds()
    }

/** [tileId]'s grid intent, [grid]. */
internal fun SavedCollection.withGridIntent(tileId: String, grid: TerminalGrid): SavedCollection =
    editTile(tileId) { it.withGridIntent(grid) }

/**
 * Without [tileId], which attached to a window that [ownerId] already shows: [ownerId] raised and
 * focused, and out of fullscreen.
 */
internal fun SavedCollection.withDuplicateDropped(
    tileId: String,
    ownerId: String,
): SavedCollection =
    withTileBounds().let { placed ->
        placed
            .copy(tiles = placed.tiles.filterNot { it.id == tileId }, fullscreenTileId = null)
            .raised(ownerId)
    }

/**
 * [tileId] on the window and pane tmux bound it to, [binding]. A remembered window name only
 * describes the window it was chosen with, so a new window drops it.
 */
internal fun SavedCollection.withBinding(
    tileId: String,
    binding: TerminalBinding,
): SavedCollection =
    editTile(tileId) { tile ->
        tile.copy(
            windowId = binding.windowId,
            paneId = binding.paneId,
            windowName = tile.windowName.takeIf { tile.windowId == binding.windowId },
        )
    }

/** These tiles with [edit] applied to [tileId]'s. */
private fun SavedCollection.editTile(tileId: String, edit: (SavedTile) -> SavedTile) =
    copy(tiles = tiles.map { if (it.id == tileId) edit(it) else it })
