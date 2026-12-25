package com.tntmux.feature.desktop

import android.content.res.Resources
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tntmux.core.connections.targetNameProblem
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.DrawerIcons
import com.tntmux.core.ui.HostTrustUi
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.workspace.ReconnectAction
import com.tntmux.core.workspace.ReconnectListing
import com.tntmux.core.workspace.ReconnectState
import com.tntmux.core.workspace.ReconnectTiles
import com.tntmux.core.workspace.TileReconnector
import com.tntmux.core.workspace.WorkspaceCommands
import com.tntmux.core.workspace.friendlyHostName
import com.tntmux.core.workspace.reconnectChoices
import com.tntmux.core.workspace.signInHost

/**
 * What the reconnect sheet's buttons do: run a choice, list again, start a named session, another
 * host, close the tile, close.
 */
internal class ReconnectSheetActions(
    val choose: (ReconnectAction) -> Unit,
    val refresh: () -> Unit,
    val newSession: (String) -> Unit,
    val anotherHost: () -> Unit,
    val closeTile: () -> Unit,
    val dismiss: () -> Unit,
)

/**
 * The reconnect sheet of [reconnector]'s tile in [saved], from what the desktop last drew of its
 * [tiles]. Another host… leaves for [routes]' host chooser; Close tile closes the tile. Nothing
 * while the sheet is closed, or once its tile has gone. Its host's held Tailscale sign-in link,
 * from [owner]'s sign-ins, shows as it arrives and goes.
 */
@Composable
internal fun DesktopReconnectSheet(
    owner: WorkspaceCommands,
    reconnector: TileReconnector,
    routes: DesktopRoutes,
    saved: SavedCollection,
    tiles: ReconnectTiles,
    trustUi: HostTrustUi,
) {
    val links = owner.signIns.collectAsState().value
    val state = reconnector.state.collectAsState().value ?: return
    val tile = saved.tiles.firstOrNull { it.id == state.tileId } ?: return
    val shown = LocalResources.current.sheetText(saved, tile, state, tiles)
    ReconnectSheet(
        shown.title,
        shown.host,
        shown.status,
        state,
        shown.rows,
        shown.newSessionName,
        shown.running,
        links[state.host.signInHost],
        reconnectActions(owner, reconnector, routes, tile),
        trustUi,
    )
}

/**
 * What the sheet says: its [title] (Reconnect, or for a live tile, choosing another window), [host]
 * and [status] lines, its [rows] once listed, and a new session's name and the taken ones.
 */
private class SheetText(
    val title: String,
    val host: String,
    val status: String,
    val rows: List<ReconnectRow>?,
    val newSessionName: String,
    val running: List<String>,
)

/**
 * What the sheet says for [tile] of [saved] in its [state], by the [tiles] as drawn: worked out
 * apart from composition.
 */
private fun Resources.sheetText(
    saved: SavedCollection,
    tile: SavedTile,
    state: ReconnectState,
    tiles: ReconnectTiles,
): SheetText {
    val listed = (state.listing as? ReconnectListing.Listed)?.sessions
    val choices = listed?.let {
        reconnectChoices(tile.id, saved, it, tile.id in tiles.live, tiles.gone.keys, tiles::named)
    }
    val host = friendlyHostName(state.host)
    val name = tiles.titles[tile.id] ?: host
    return SheetText(
        if (tile.id in tiles.live) getString(R.string.desktop_choose_a_window_for, name)
        else getString(R.string.desktop_reconnect, name),
        host,
        reconnectStatus(host, tiles.gone[tile.id], tiles.named(tile.id)),
        choices?.let { reconnectRows(tile.id, it, tiles.titles) },
        choices?.newSessionName.orEmpty(),
        listed.orEmpty().map { it.name },
    )
}

/**
 * The sheet's buttons for [tile]: built apart from composition, so its callbacks are plain lambdas.
 */
private fun reconnectActions(
    owner: WorkspaceCommands,
    reconnector: TileReconnector,
    routes: DesktopRoutes,
    tile: SavedTile,
) =
    ReconnectSheetActions(
        choose = reconnector::choose,
        refresh = reconnector::refresh,
        newSession = { name -> reconnector.choose(ReconnectAction.NewSession(tile.id, name)) },
        anotherHost = {
            reconnector.close()
            routes.chooseHost(tile)
        },
        closeTile = {
            reconnector.close()
            owner.closeTile(tile.id)
        },
        dismiss = reconnector::close,
    )

/**
 * The reconnect sheet, headed [title], for a tile on [host]: its [status], then what its host runs
 * now as [rows] (null while listing or when listing failed, per [state]): one-tap suggestions
 * first, then each session over its windows; a new session ([newSessionName] to start from, not one
 * of the [running] sessions' names). Below the list, always in view: [signIn]'s prompt while the
 * listing or a choice waits on the host's held Tailscale login (it continues by itself once the
 * user signs in), a failed choice's reason, Another host… and Close tile; then Cancel. Nothing acts
 * while a choice is [ReconnectState.pending].
 */
@Composable
internal fun ReconnectSheet(
    title: String,
    host: String,
    status: String,
    state: ReconnectState,
    rows: List<ReconnectRow>?,
    newSessionName: String,
    running: List<String>,
    signIn: String?,
    actions: ReconnectSheetActions,
    trustUi: HostTrustUi,
) {
    val naming = remember(state.tileId) { mutableStateOf<String?>(null) }
    val enabled = !state.pending
    AppDialog(
        onDismissRequest = actions.dismiss,
        title = {
            Column {
                Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    status,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        text = {
            Column {
                Column(
                    Modifier.weight(1f, fill = false)
                        .heightIn(max = 440.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    when (val listing = state.listing) {
                        ReconnectListing.Loading ->
                            Row(
                                Modifier.padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(12.dp))
                                Text(stringResource(R.string.desktop_loading_host_sessions, host))
                            }
                        is ReconnectListing.Failed -> {
                            Text(listing.message, color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = actions.refresh) {
                                Text(stringResource(R.string.desktop_try_again))
                            }
                        }
                        // Listed: its rows, then a new session.
                        else -> {
                            ReconnectRows(host, rows!!, enabled, actions)
                            NewSessionRow(naming, newSessionName, running, enabled, actions)
                        }
                    }
                }
                // Out of the list's scroll, so a long list never hides them.
                if (
                    signIn != null && (state.listing == ReconnectListing.Loading || state.pending)
                ) {
                    trustUi.signIn(signIn, Modifier.padding(top = 8.dp))
                }
                state.error?.let {
                    Text(
                        it,
                        Modifier.padding(top = 8.dp).testTag("Reconnect error"),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                SheetAction(
                    DrawerIcons.AnotherHost,
                    stringResource(R.string.desktop_another_host),
                    ButtonDefaults.textButtonColors(),
                    enabled,
                    actions.anotherHost,
                )
                SheetAction(
                    DrawerIcons.ClearFocus,
                    stringResource(R.string.desktop_close_tile),
                    ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    enabled,
                    actions.closeTile,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = actions.dismiss) { Text(stringResource(UiR.string.cancel)) }
        },
        dismissButton = {},
    )
}

/** Another host… or Close tile: drawn as New session… is, an icon then its [label]. */
@Composable
@NonRestartableComposable
private fun SheetAction(
    icon: ImageVector,
    label: String,
    colors: ButtonColors,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    TextButton(onClick = onClick, enabled = enabled, colors = colors) {
        Icon(icon, contentDescription = null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
}

/**
 * The listed rows: one-tap buttons, then the host's sessions over their windows, or a line saying
 * it runs none.
 */
@Composable
@NonRestartableComposable
private fun ReconnectRows(
    host: String,
    rows: List<ReconnectRow>,
    enabled: Boolean,
    actions: ReconnectSheetActions,
) {
    for (row in
        rows.filter { it.kind == ReconnectRowKind.ALL || it.kind == ReconnectRowKind.SUGGESTED }) {
        FilledTonalButton(
            onClick = chooseAction(actions, row.action!!),
            Modifier.fillMaxWidth().testTag("Reconnect ${row.label}"),
            enabled = enabled,
        ) {
            Icon(DrawerIcons.Reconnect, contentDescription = null, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(row.label, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(row.note!!, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    val listed = rows.filter {
        it.kind == ReconnectRowKind.SESSION || it.kind == ReconnectRowKind.WINDOW
    }
    Text(
        stringResource(R.string.desktop_on, host),
        Modifier.padding(top = 8.dp),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
    if (listed.isEmpty())
        Text(
            stringResource(R.string.desktop_empty_host_sessions),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    for (row in listed) ReconnectListRow(
        row,
        if (row.kind == ReconnectRowKind.SESSION) DrawerIcons.Connections else DrawerIcons.Tile,
        enabled,
        actions,
    )
}

/**
 * A session's or window's row, as the drawer's: a window indented under its session. One that can't
 * be chosen now is dimmed and takes no tap; its note says why.
 */
@Composable
@NonRestartableComposable
private fun ReconnectListRow(
    row: ReconnectRow,
    icon: ImageVector,
    enabled: Boolean,
    actions: ReconnectSheetActions,
) {
    val action = row.action?.takeIf { enabled }
    val tint =
        if (action != null) MaterialTheme.colorScheme.onSurface
        else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .then(
                if (action != null)
                    Modifier.clickable(role = Role.Button, onClick = chooseAction(actions, action))
                else Modifier,
            )
            .testTag("Reconnect ${row.kind.name.lowercase()} ${row.label}")
            .padding(
                start = if (row.kind == ReconnectRowKind.WINDOW) 28.dp else 4.dp,
                end = 4.dp,
                top = 4.dp,
                bottom = 4.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, Modifier.size(20.dp), tint = tint)
        Spacer(Modifier.width(12.dp))
        Text(
            row.label,
            Modifier.weight(1f),
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style =
                if (row.kind == ReconnectRowKind.SESSION) MaterialTheme.typography.titleSmall
                else MaterialTheme.typography.bodyLarge,
        )
        row.note?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * New session…, which opens a field for its name (starting from [suggested]) and Start, checked as
 * tmux names are.
 */
@Composable
@NonRestartableComposable
private fun NewSessionRow(
    naming: MutableState<String?>,
    suggested: String,
    running: List<String>,
    enabled: Boolean,
    actions: ReconnectSheetActions,
) {
    val name = naming.value
    if (name == null) {
        TextButton(
            onClick = nameAction(naming, suggested),
            enabled = enabled,
            modifier = Modifier.testTag("Reconnect new session"),
        ) {
            Icon(DrawerIcons.Add, contentDescription = null, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.desktop_new_session))
        }
        return
    }
    val problem = targetNameProblem(name, session = true, existing = running)
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            name,
            renameAction(naming),
            Modifier.weight(1f).testTag("Reconnect session name"),
            label = { Text(stringResource(R.string.desktop_session_name)) },
            singleLine = true,
            isError = problem != null,
            supportingText = problem?.let { { Text(it) } },
        )
        TextButton(onClick = startAction(actions, name), enabled = enabled && problem == null) {
            Text(stringResource(R.string.desktop_start))
        }
    }
}

// Bound outside composition, so callbacks aren't memoized behind changed() checks.
private fun chooseAction(actions: ReconnectSheetActions, action: ReconnectAction): () -> Unit = {
    actions.choose(action)
}

private fun nameAction(naming: MutableState<String?>, suggested: String): () -> Unit = {
    naming.value = suggested
}

private fun renameAction(naming: MutableState<String?>): (String) -> Unit = { naming.value = it }

private fun startAction(actions: ReconnectSheetActions, name: String): () -> Unit = {
    actions.newSession(name)
}
