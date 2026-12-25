package com.tntmux.core.testing

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.model.withTileBounds
import com.tntmux.core.workspace.WorkspaceKey

val identity = SessionTargetIdentity(123u, 100u, 101u)

fun twoTileCollection() =
    SavedCollection(
        tiles =
            listOf(
                SavedTile(
                    "a",
                    host().id,
                    host().connectionFingerprint(),
                    42u,
                    identity,
                    2u,
                    7u,
                    TerminalGrid(80, 24),
                ),
                SavedTile(
                    "b",
                    host().id,
                    host().connectionFingerprint(),
                    43u,
                    identity,
                    3u,
                    8u,
                    TerminalGrid(80, 24),
                ),
            ),
        focusedTileId = "b",
    )

/** The workspace's keys for [twoTileCollection]'s tiles, a then b. */
fun twoTileKeys() =
    listOf(WorkspaceKey(host().id, 42u, 2u, "a"), WorkspaceKey(host().id, 43u, 3u, "b"))

fun navigationCollection() =
    twoTileCollection().let { saved ->
        saved
            .copy(
                focusedTileId = "a",
                viewport = DesktopViewport(100f, 20f, 1f),
                tiles = saved.tiles.map { it.copy(sessionId = 42u) },
            )
            .withTileBounds()
    }
