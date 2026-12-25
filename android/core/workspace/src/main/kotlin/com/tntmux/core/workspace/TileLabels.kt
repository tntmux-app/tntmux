package com.tntmux.core.workspace

import com.tntmux.core.connections.TerminalWindow
import com.tntmux.core.connections.disambiguate
import com.tntmux.core.connections.windowLabels
import com.tntmux.core.model.SavedHost

/** The catalog's name for a tile's host, else its address. */
fun friendlyHostName(catalogHost: SavedHost): String =
    catalogHost.displayName.ifBlank { catalogHost.address }

/**
 * A tile's window name, its host's friendly name (shown beside every title) and the user's label.
 */
data class TileLabel(
    val id: String,
    private val window: String,
    val host: String,
    private val label: String? = null,
) {
    val title: String
        get() = listOfNotNull(label, window.ifBlank { null }).joinToString(" · ").ifEmpty { host }
}

/**
 * Every title has one shape, `[label · ]window`, with the host always beside it. Only titles
 * identical on the same host get ordinals.
 */
fun tileLabels(tiles: List<TileLabel>): Map<String, String> =
    tiles
        .groupBy { it.host }
        .values
        .flatMap { host -> disambiguate(host.associate { it.id to it.title }).entries }
        .associate { it.key to it.value }

fun paneLabels(
    frame: TerminalWindowFrame,
    fallback: String,
    currentTitles: Map<ULong, String> = emptyMap(),
): Map<ULong, String> =
    windowLabels(
        frame.panes.map {
            TerminalWindow(
                it.snapshot.id,
                shellTitle = currentTitles[it.snapshot.id] ?: it.snapshot.title,
            )
        },
        fallback,
    )
