package com.tntmux.core.workspace

import com.tntmux.core.model.MAX_TILE_LABEL
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.text.isDisplaySafe

/** The tile already owning this physical window, using the same match as explicit selection. */
fun SavedCollection.tileFor(
    hostId: String,
    identity: SessionTargetIdentity,
    windowId: ULong,
): SavedTile? = tiles.firstOrNull {
    it.hostId == hostId &&
        it.windowId == windowId &&
        it.identity.serverPid == identity.serverPid &&
        it.identity.serverStarted == identity.serverStarted
}

/** A tile's saved label, or none for a tile closed meanwhile. */
fun SavedCollection.labelOf(tileId: String): String? = tiles.firstOrNull { it.id == tileId }?.label

/** Why a typed tile label cannot be saved; blank clears the label. */
fun tileLabelProblem(label: String): String? =
    label.trim().let { trimmed ->
        when {
            trimmed.length > MAX_TILE_LABEL -> "Use at most $MAX_TILE_LABEL characters."
            !trimmed.isDisplaySafe() -> "Use printable characters only."
            else -> null
        }
    }
