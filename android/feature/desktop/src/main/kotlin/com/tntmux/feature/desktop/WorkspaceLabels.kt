package com.tntmux.feature.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.ui.res.stringResource
import com.tntmux.core.connections.TerminalWindow
import com.tntmux.core.connections.displayTitle
import com.tntmux.core.connections.windowLabels
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.workspace.TerminalBinding
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.TileLabel
import com.tntmux.core.workspace.WorkspaceCommands
import com.tntmux.core.workspace.friendlyHostName
import com.tntmux.core.workspace.tileLabels

/**
 * A tile's title, its live or remembered session name and its host's friendly name beside the title
 * ([host], empty where the title already is the host's), and that name itself ([hostName]).
 */
internal data class TileNames(
    val label: String,
    val session: String,
    val host: String,
    val hostName: String,
)

/** Read observable names once for all chrome, including hidden/off-page tiles. */
@Composable
internal fun workspaceNames(
    owner: WorkspaceCommands,
    saved: SavedCollection,
): Map<String, TileNames> {
    val catalog = owner.hostCatalog.collectAsState(null).value?.hosts?.associateBy { it.id }
    val live =
        saved.tiles.associate { tile ->
            key(tile.id) {
                val controller = owner.controller(tile.id)
                tile.id to
                    TileLive(
                        controller?.windows?.collectAsState()?.value.orEmpty(),
                        controller?.binding?.collectAsState()?.value,
                        controller?.state?.collectAsState()?.value,
                    )
            }
        }
    return tileNames(saved, catalog, stringResource(R.string.desktop_saved_host)) { live[it] }
}

/**
 * What a tile's names come from while it is connected: its session's windows, its binding, and its
 * state.
 */
internal data class TileLive(
    val windows: List<TerminalWindow>,
    val binding: TerminalBinding?,
    val state: TerminalUiState?,
)

/** Every tile's names from the host [catalog] (null while unread) and each tile's [live] values. */
internal fun tileNames(
    saved: SavedCollection,
    catalog: Map<String, SavedHost>?,
    savedHost: String,
    live: (String) -> TileLive?,
): Map<String, TileNames> {
    val tiles =
        saved.tiles.map { tile ->
            val values = live(tile.id)
            val session =
                when (val state = values?.state) {
                    is TerminalUiState.Live -> state.sessionName
                    is TerminalUiState.Reconnecting -> state.lastLive.sessionName
                    else -> ""
                }
            // Offline tiles keep the last explicitly chosen names; live names always win. A window
            // with
            // no name or shell title falls back to its session, then the host.
            val sessionName = session.ifEmpty { tile.sessionName.orEmpty() }
            val hostName = catalog?.get(tile.hostId)?.let(::friendlyHostName) ?: savedHost
            val fallback = sessionName.ifEmpty { hostName }
            val window =
                windowLabels(values?.windows.orEmpty(), fallback)[
                    values?.binding?.windowId ?: tile.windowId]
                    ?: displayTitle(tile.windowName.orEmpty(), "", fallback)
            TileLabel(tile.id, window, hostName, tile.label) to sessionName
        }
    val labels = tileLabels(tiles.map { it.first })
    // A title that fell back to the host needs no host beside it.
    return tiles.associate { (tile, session) ->
        labels.getValue(tile.id).let { title ->
            tile.id to
                TileNames(title, session, tile.host.takeUnless { it == title }.orEmpty(), tile.host)
        }
    }
}
