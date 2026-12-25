package com.tntmux.feature.desktop

import android.content.res.Resources
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.ui.windowsText
import com.tntmux.core.workspace.ReconnectAction
import com.tntmux.core.workspace.ReconnectChoices
import com.tntmux.core.workspace.ReconnectSuggestion
import com.tntmux.core.workspace.ReconnectWindow
import com.tntmux.core.workspace.TargetLoss
import com.tntmux.core.workspace.TileWas

/** What a row of the sheet is: the one-tap rows, then each session over its windows. */
internal enum class ReconnectRowKind {
    ALL,
    SUGGESTED,
    SESSION,
    WINDOW,
}

/**
 * One row of the sheet: its [label] and [note], and what a tap does ([action]; null when it can't
 * be chosen).
 */
internal data class ReconnectRow(
    val kind: ReconnectRowKind,
    val label: String,
    val note: String?,
    val action: ReconnectAction?,
)

/** A listed window's name as the sheet shows it: its label, else its tmux name, else its number. */
private fun Resources.windowName(window: WindowSummary): String =
    window.displayName
        .ifBlank { window.name }
        .ifBlank { getString(R.string.desktop_window_number, window.index.toLong()) }

/** A listed session's name as the sheet shows it. */
private fun SessionSummary.shown(): String = displayName.ifBlank { name }

/**
 * The sheet's rows for tile [tileId] from its [choices]: reconnecting all (naming them by [labels],
 * the tiles' titles), the suggestion, then each session (a tap takes its active window, if it can
 * be chosen) over its windows, each saying whether it is this tile's, shows in another tile, or is
 * its session's active one. Its own window can be chosen while not live.
 */
internal fun Resources.reconnectRows(
    tileId: String,
    choices: ReconnectChoices,
    labels: Map<String, String>,
): List<ReconnectRow> = buildList {
    if (choices.all.isNotEmpty())
        add(
            ReconnectRow(
                ReconnectRowKind.ALL,
                getQuantityString(
                    R.plurals.desktop_reconnect_all,
                    choices.all.size,
                    choices.all.size,
                ),
                getString(
                    R.string.desktop_reconnect_all_names,
                    choices.all.joinToString(", ") {
                        getString(
                            R.string.desktop_quoted_name,
                            labels[it.tileId] ?: windowName(it.window),
                        )
                    },
                ),
                ReconnectAction.All(choices.all),
            ),
        )
    choices.suggestion?.let { suggestion ->
        add(
            when (suggestion) {
                is ReconnectSuggestion.Reattach ->
                    ReconnectRow(
                        ReconnectRowKind.SUGGESTED,
                        getString(
                            R.string.desktop_reattach_to,
                            suggestion.session.shown(),
                            windowName(suggestion.window),
                        ),
                        getString(R.string.desktop_window_running),
                        ReconnectAction.Window(tileId, suggestion.session, suggestion.window),
                    )
                is ReconnectSuggestion.Window ->
                    ReconnectRow(
                        ReconnectRowKind.SUGGESTED,
                        getString(
                            R.string.desktop_session_and_window,
                            suggestion.session.shown(),
                            windowName(suggestion.window),
                        ),
                        getString(R.string.desktop_same_session_and_window_names),
                        ReconnectAction.Window(tileId, suggestion.session, suggestion.window),
                    )
                is ReconnectSuggestion.NewWindow ->
                    ReconnectRow(
                        ReconnectRowKind.SUGGESTED,
                        getString(
                            R.string.desktop_new_window_in,
                            suggestion.name,
                            suggestion.session.shown(),
                        ),
                        getString(R.string.desktop_session_without_window),
                        ReconnectAction.NewWindow(tileId, suggestion.session, suggestion.name),
                    )
                is ReconnectSuggestion.NewSession ->
                    ReconnectRow(
                        ReconnectRowKind.SUGGESTED,
                        getString(R.string.desktop_start_session, suggestion.name),
                        getString(R.string.desktop_session_not_running),
                        ReconnectAction.NewSession(tileId, suggestion.name),
                    )
            },
        )
    }
    // Another tile's window can't be chosen, nor this tile's while it shows it.
    fun ReconnectWindow.free() = tiledBy == null && !(here && choices.live)
    for (listed in choices.sessions) {
        val active = listed.windows.firstOrNull { it.window.active && it.free() }
        add(
            ReconnectRow(
                ReconnectRowKind.SESSION,
                listed.session.shown(),
                windowsText(listed.session.windows),
                active?.let { ReconnectAction.Window(tileId, listed.session, it.window) },
            ),
        )
        for (window in listed.windows) add(
            ReconnectRow(
                ReconnectRowKind.WINDOW,
                windowName(window.window),
                when {
                    window.here ->
                        if (choices.live) getString(R.string.desktop_shown_here)
                        else getString(R.string.desktop_this_tiles)
                    window.tiledBy != null ->
                        labels[window.tiledBy]?.let {
                            getString(R.string.desktop_shown_in_tile, it)
                        } ?: getString(R.string.desktop_shown_in_another_tile)
                    window.window.active -> getString(R.string.desktop_active)
                    else -> null
                },
                ReconnectAction.Window(tileId, listed.session, window.window).takeIf {
                    window.free()
                },
            ),
        )
    }
}

/**
 * The sheet's line under its title: the tile's [host], and what has gone ([gone], by the names it
 * [was] showing).
 */
internal fun Resources.reconnectStatus(host: String, gone: TargetLoss?, was: TileWas): String {
    val session = was.session?.takeIf(String::isNotBlank)
    val window = was.window?.takeIf(String::isNotBlank)
    return when (gone) {
        TargetLoss.SESSION ->
            if (session == null) getString(R.string.desktop_host_session_gone, host)
            else getString(R.string.desktop_host_named_session_gone, host, session)
        TargetLoss.WINDOW ->
            if (window == null) getString(R.string.desktop_host_window_gone, host)
            else getString(R.string.desktop_host_named_window_gone, host, window)
        null -> host
    }
}
