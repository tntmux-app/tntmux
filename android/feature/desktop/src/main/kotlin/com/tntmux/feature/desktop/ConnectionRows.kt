package com.tntmux.feature.desktop

import android.content.res.Resources
import com.tntmux.core.connections.signInSite
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.workspace.TargetLoss
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.friendlyHostName
import com.tntmux.core.workspace.waitsForUser
import com.tntmux.ffi.CloseReason

/** Presentation tone of a tile's connection status. */
internal enum class StatusTone {
    LIVE,
    BUSY,
    ATTENTION,
    OFFLINE,
}

internal data class TileStatus(val label: String, val detail: String?, val tone: StatusTone)

/**
 * Human status text: state class names and tmux ids never reach the UI. A tile attempting its
 * connection while its host's Tailscale login is held ([signIn], its link) says that's what it
 * waits for, and where to sign in.
 */
internal fun Resources.tileStatus(
    terminal: TerminalUiState?,
    attention: String?,
    stopping: Boolean,
    signIn: String? = null,
): TileStatus =
    when {
        attention != null ->
            TileStatus(getString(R.string.desktop_needs_attention), attention, StatusTone.ATTENTION)
        terminal == null && stopping ->
            TileStatus(getString(R.string.desktop_disconnecting), null, StatusTone.BUSY)
        terminal == null ->
            TileStatus(getString(R.string.desktop_disconnected), null, StatusTone.OFFLINE)
        signIn != null && attempting(terminal) ->
            TileStatus(
                getString(R.string.desktop_tailscale_sign_in_needed),
                signInSite(signIn),
                StatusTone.ATTENTION,
            )
        else ->
            when (terminal) {
                TerminalUiState.Attaching ->
                    TileStatus(getString(R.string.desktop_connecting), null, StatusTone.BUSY)
                is TerminalUiState.Live ->
                    TileStatus(getString(R.string.desktop_live), null, StatusTone.LIVE)
                is TerminalUiState.Reconnecting ->
                    terminal.gone?.let {
                        TileStatus(goneLabel(it), terminal.errorMessage, StatusTone.ATTENTION)
                    }
                        ?: if (waitsForUser(terminal))
                            TileStatus(
                                getString(R.string.desktop_failed),
                                terminal.errorMessage,
                                StatusTone.ATTENTION,
                            )
                        else
                            TileStatus(
                                getString(R.string.desktop_status_reconnecting),
                                terminal.errorMessage,
                                StatusTone.BUSY,
                            )
                is TerminalUiState.TrustPrompt ->
                    TileStatus(
                        getString(R.string.desktop_confirm_host_key),
                        null,
                        StatusTone.ATTENTION,
                    )
                is TerminalUiState.HardFail ->
                    TileStatus(
                        if (terminal.revoked) getString(R.string.desktop_host_key_revoked)
                        else getString(R.string.desktop_host_key_changed),
                        null,
                        StatusTone.ATTENTION,
                    )
                is TerminalUiState.Closed ->
                    TileStatus(
                        when (terminal.reason) {
                            CloseReason.DETACHED -> getString(R.string.desktop_detached)
                            CloseReason.REMOTE_EXIT -> getString(R.string.desktop_session_ended)
                            CloseReason.TRANSPORT_LOST ->
                                getString(R.string.desktop_connection_lost)
                        },
                        null,
                        StatusTone.OFFLINE,
                    )
                // One the workspace retries by itself is reconnecting; one waiting for the user
                // failed.
                is TerminalUiState.Failed ->
                    terminal.gone?.let {
                        TileStatus(goneLabel(it), terminal.message, StatusTone.ATTENTION)
                    }
                        ?: if (terminal.retry != null)
                            TileStatus(
                                getString(R.string.desktop_status_reconnecting),
                                terminal.message,
                                StatusTone.BUSY,
                            )
                        else
                            TileStatus(
                                getString(R.string.desktop_failed),
                                terminal.message,
                                StatusTone.ATTENTION,
                            )
            }
    }

/**
 * Whether [terminal] is attempting its connection (attaching, or retried by the workspace with
 * nothing gone), so a held sign-in on its host can be what it waits for. A closed tile or a failure
 * waiting for the user isn't.
 */
private fun attempting(terminal: TerminalUiState): Boolean =
    when (terminal) {
        TerminalUiState.Attaching -> true
        is TerminalUiState.Failed -> terminal.retry != null && terminal.gone == null
        is TerminalUiState.Reconnecting ->
            terminal.gone == null && (terminal.retry != null || terminal.inFlight)
        else -> false
    }

/** A tile whose target has gone, as its row says it. */
private fun Resources.goneLabel(loss: TargetLoss) =
    if (loss == TargetLoss.SESSION) getString(R.string.desktop_session_gone)
    else getString(R.string.desktop_window_gone)

internal data class OpenTileRow(
    val tile: SavedTile,
    val label: String,
    val hostTitle: String,
    val status: TileStatus,
)

/**
 * Every open tile on the desktop, sorted by friendly host name, then tile label, then ID. Ordering
 * is deterministic and never depends on stacking or focus.
 */
internal fun Resources.openTileRows(
    saved: SavedCollection,
    hosts: Map<String, SavedHost>?,
    labels: Map<String, String>,
    statuses: Map<String, TileStatus>,
): List<OpenTileRow> =
    saved.tiles
        .map { tile ->
            // Null hosts: the catalog isn't readable yet, so no host is reported removed.
            val host = hosts?.get(tile.hostId)
            val hostTitle =
                host?.let(::friendlyHostName)
                    ?: if (hosts != null) getString(R.string.desktop_removed_host)
                    else getString(R.string.desktop_saved_host)
            OpenTileRow(
                tile = tile,
                label = labels.getValue(tile.id),
                hostTitle = hostTitle,
                status = statuses.getValue(tile.id),
            )
        }
        .sortedWith(
            compareBy(String.CASE_INSENSITIVE_ORDER, OpenTileRow::hostTitle)
                .thenBy(String.CASE_INSENSITIVE_ORDER, OpenTileRow::label)
                .thenBy { it.tile.id },
        )
