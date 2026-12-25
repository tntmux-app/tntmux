package com.tntmux.feature.desktop

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.tntmux.core.model.BAR_COLOR_PROBLEM
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.barHex
import com.tntmux.core.model.rememberedName
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.BarColorPicker
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.ui.barColorName
import com.tntmux.core.workspace.WorkspaceCommands
import com.tntmux.core.workspace.colorOf
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch

/** Where a tile's title bar color is chosen, the most specific first. */
private enum class BarLevel {
    TILE,
    SESSION,
    CONNECTION,
}

/**
 * A level's row: its [label], its picker's [heading], its saved color ([stored], blank for none)
 * and how a new one is saved.
 */
private class BarLevelRow(
    val level: BarLevel,
    val label: String,
    val heading: String,
    val stored: String,
    val save: (String) -> Deferred<Boolean>,
)

/**
 * [tile]'s rows: its own; its session's, named [session] (none without a name); its connection's,
 * [host] as the catalog has it, named [hostName] (none once removed). Built outside composition, so
 * its callbacks are plain lambdas.
 */
private fun Resources.barLevelRows(
    owner: WorkspaceCommands,
    saved: SavedCollection,
    tile: SavedTile,
    session: String?,
    host: SavedHost?,
    hostName: String,
): List<BarLevelRow> =
    listOfNotNull(
        BarLevelRow(
            BarLevel.TILE,
            getString(R.string.desktop_this_tile),
            getString(R.string.desktop_color_for_this_tile),
            tile.barColor.orEmpty(),
        ) {
            owner.setTileColor(tile.id, it)
        },
        session?.let { name ->
            BarLevelRow(
                BarLevel.SESSION,
                getString(R.string.desktop_session, name),
                getString(R.string.desktop_color_for_session, name),
                saved.sessionColors.colorOf(tile.hostId, name).orEmpty(),
            ) {
                owner.setSessionColor(tile.id, name, it)
            }
        },
        host?.let {
            BarLevelRow(
                BarLevel.CONNECTION,
                getString(R.string.desktop_connection, hostName),
                getString(R.string.desktop_color_for_connection, hostName),
                it.barColor.orEmpty(),
            ) { color ->
                owner.setConnectionColor(it.id, color)
            }
        },
    )

/**
 * Title bar color…: [tileId]'s color in [saved] at each level it can be chosen at, this tile, its
 * tmux session (by the name its title shows) and its connection, each row saying what is set there
 * and which shows. The session's row needs a name and the connection's a saved host. Save writes
 * each level changed through [owner], one acknowledged write each; None goes back to the next
 * level's color. Nothing shows once the tile has gone.
 */
@Composable
internal fun BarColorDialog(
    owner: WorkspaceCommands,
    saved: SavedCollection,
    tileId: String,
    onDismiss: () -> Unit,
) {
    val tile = saved.tiles.firstOrNull { it.id == tileId } ?: return
    val names = workspaceNames(owner, saved).getValue(tileId)
    val host =
        owner.hostCatalog.collectAsState(null).value?.hosts?.firstOrNull { it.id == tile.hostId }
    val resources = LocalResources.current
    val rows =
        resources.barLevelRows(
            owner,
            saved,
            tile,
            rememberedName(names.session),
            host,
            names.hostName,
        )
    // Only what was changed here: the rest follows the saved colors as they arrive.
    var edits by remember(tileId) { mutableStateOf(mapOf<BarLevel, String>()) }
    fun value(row: BarLevelRow) = edits[row.level] ?: row.stored
    // The level chosen (or edited), else the one whose saved color shows, else this tile: an edit
    // never moves it.
    var chosen by remember(tileId) { mutableStateOf<BarLevel?>(null) }
    val shows = rows.firstOrNull { barHex(value(it)) != null }
    val row =
        rows.firstOrNull { it.level == chosen }
            ?: rows.firstOrNull { barHex(it.stored) != null }
            ?: rows.first()
    var pending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val invalid = rows.any { value(it).isNotBlank() && barHex(value(it)) == null }
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.desktop_title_bar_color)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.desktop_bar_color_priority),
                )
                Column(Modifier.selectableGroup()) {
                    for (each in rows) {
                        val color = resources.barColorName(value(each))
                        val state =
                            if (each == shows) stringResource(R.string.desktop_shown_color, color)
                            else color
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                                each == row,
                                role = Role.RadioButton,
                            ) {
                                chosen = each.level
                            },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(each == row, onClick = null)
                            Column(Modifier.padding(start = 12.dp)) {
                                Text(each.label)
                                Text(
                                    state,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
                // Each level's picker starts afresh: its Custom field open only for a color no
                // swatch has.
                key(row.level) {
                    BarColorPicker(
                        value(row),
                        {
                            chosen = row.level
                            edits = edits + (row.level to it)
                            failed = false
                        },
                        BAR_COLOR_PROBLEM.takeIf {
                            value(row).isNotBlank() && barHex(value(row)) == null
                        },
                        row.heading,
                    )
                }
                if (failed)
                    Text(
                        stringResource(R.string.desktop_save_color_failed),
                        color = MaterialTheme.colorScheme.error,
                    )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    pending = true
                    scope.launch {
                        try {
                            val writes =
                                rows
                                    .filter { barHex(value(it)) != barHex(it.stored) }
                                    .map { it.save(value(it)) }
                            if (writes.all { it.await() }) onDismiss() else failed = true
                        } finally {
                            pending = false
                        }
                    }
                },
                enabled = !invalid && !pending,
            ) {
                Text(stringResource(UiR.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !pending) {
                Text(stringResource(UiR.string.cancel))
            }
        },
    )
}
