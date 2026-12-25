package com.tntmux.core.workspace

import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.raised
import com.tntmux.core.model.withTileBounds

enum class NavigationKind {
    WINDOW,
    TILE,
}

/** Immutable origin: a queued gesture must never acquire a different destination. */
data class NavigationRequest(
    val source: SavedCollection,
    val kind: NavigationKind,
    val targetId: String,
)

fun SavedCollection.windowDestinations(): List<SavedTile> {
    val source =
        tiles.firstOrNull { it.id == focusedTileId && it.windowId != null } ?: return emptyList()
    return tiles
        .filter {
            it.windowId != null &&
                it.hostId == source.hostId &&
                it.hostFingerprint == source.hostFingerprint &&
                it.sessionId == source.sessionId &&
                it.identity == source.identity
        }
        .sortedBy { it.windowId }
}

/** Fullscreen swipe order: the desktop's tiles by left edge, then top, then id (not stacking). */
fun SavedCollection.fullscreenTiles(): List<SavedTile> =
    if (fullscreenTileId == null) emptyList() else tilesInOrder()

/** The desktop's tiles by left edge, then top, then id. */
internal fun SavedCollection.tilesInOrder(): List<SavedTile> =
    withTileBounds().tiles.sortedWith(compareBy({ it.bounds!!.x }, { it.bounds!!.y }, { it.id }))

fun SavedCollection.navigationRequest(kind: NavigationKind, direction: Int): NavigationRequest? {
    require(direction == -1 || direction == 1)
    val ids =
        when (kind) {
            NavigationKind.WINDOW -> windowDestinations().map { it.id }
            NavigationKind.TILE -> fullscreenTiles().map { it.id }
        }
    val index = ids.indexOf(focusedTileId)
    if (index < 0) return null
    return ids.getOrNull(index + direction)?.let { NavigationRequest(withTileBounds(), kind, it) }
}

fun SavedCollection.applyNavigation(request: NavigationRequest): SavedCollection {
    val placed = withTileBounds()
    check(placed == request.source) { "Navigation changed. Try again." }
    check(
        listOf(-1, 1).any {
            placed.navigationRequest(request.kind, it)?.targetId == request.targetId
        },
    ) {
        "Navigation destination is no longer available"
    }
    return when (request.kind) {
        NavigationKind.WINDOW ->
            placed
                .raised(request.targetId)
                .copy(
                    fullscreenTileId = request.targetId.takeIf { placed.fullscreenTileId != null },
                )
        NavigationKind.TILE ->
            placed
                .raised(request.targetId)
                .copy(
                    fullscreenTileId = request.targetId,
                )
    }
}

/**
 * The fullscreen tile and its swipe neighbours, which stay pre-sized and live so a swipe shows them
 * without a refresh.
 */
fun SavedCollection.fullscreenPresentationSet(): Set<String> {
    val order = fullscreenTiles().map { it.id }
    val index = order.indexOf(fullscreenTileId)
    return if (index < 0) emptySet()
    else order.subList(maxOf(0, index - 1), minOf(order.size, index + 2)).toSet()
}

/** The swipe the strip commits, only while [anchor] is still the saved fullscreen tile. */
fun SavedCollection.stripCommit(anchor: String, direction: Int): NavigationRequest? =
    if (fullscreenTileId == anchor) navigationRequest(NavigationKind.TILE, direction) else null

/** The tiles in a fullscreen strip: its anchor and, while one is revealed, that neighbour. */
fun SavedCollection.stripTiles(anchor: String, revealed: Int): List<String> =
    listOfNotNull(anchor, if (revealed == 0) null else fullscreenNeighbour(anchor, revealed))

/** A strip tile's place: the anchor at 0 and a neighbour a width beside it; at rest all at 0. */
fun SavedCollection.stripSlot(anchor: String, revealed: Int, tileId: String): Int =
    when {
        revealed == 0 || tileId == anchor -> 0
        fullscreenNeighbour(anchor, -1) == tileId -> -1
        else -> 1
    }

/** The tile beside [tileId] in fullscreen swipe order, -1 previous or +1 next. */
fun SavedCollection.fullscreenNeighbour(tileId: String, direction: Int): String? {
    val order = fullscreenTiles().map { it.id }
    val index = order.indexOf(tileId)
    return if (index < 0) null else order.getOrNull(index + direction)
}
