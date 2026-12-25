package com.tntmux.core.testing

import com.tntmux.core.model.SavedHost
import com.tntmux.core.workspace.ReseedReason
import com.tntmux.core.workspace.TileEnergy
import com.tntmux.core.workspace.WorkspaceEnergy

/** Counts nothing, for a test whose workspace's energy no test reads. */
object NoWorkspaceEnergy : WorkspaceEnergy {
    override fun foregrounded() = Unit

    override fun backgrounded(openTiles: Boolean) = Unit

    override fun exited() = Unit

    override fun tile(tileId: String?): TileEnergy = NoTileEnergy

    override fun userActivity() = Unit

    override fun windowFocus(focused: Boolean) = Unit

    override fun recoveryAttempt(host: SavedHost) = Unit

    override fun recoveryResult(host: SavedHost, retryable: Boolean?) = Unit
}

/** Counts nothing, for a test whose tile's energy no test reads. */
object NoTileEnergy : TileEnergy {
    override fun closed() = Unit

    override fun output(bytes: Int) = Unit

    override fun input() = Unit

    override fun visibility(wanted: Boolean, foreground: Boolean) = Unit

    override fun presentation(presenters: Set<Any>, foreground: Boolean) = Unit

    override fun partiallyExposed(partial: Boolean) = Unit

    override fun reduced(reduced: Boolean) = Unit

    override fun reseed(reason: ReseedReason, bytes: Long) = Unit

    override fun live(suspended: Boolean, reconnecting: Any?) = Unit
}
