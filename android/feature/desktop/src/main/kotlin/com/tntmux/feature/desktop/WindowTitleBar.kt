package com.tntmux.feature.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.tntmux.core.connections.TerminalWindow
import com.tntmux.core.connections.windowLabels
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.DrawerIcons
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.workspace.TmuxManageKind
import com.tntmux.core.workspace.WorkspaceCommands
import com.tntmux.core.workspace.tileLabelProblem
import kotlinx.coroutines.launch

/**
 * A tile menu's items. `Exit tmux mode` comes first when the pane taking keys is in a tmux mode
 * ([onExitTmuxMode]). `Reconnect…` follows for a tile whose target has gone ([onReconnect], its
 * reconnect sheet). The session's windows follow, with the current one checked, and `New window`
 * with them. These items always follow: `Commands…` (the palette for this tile), `Select text`
 * ([onSelectText], while mouse reporting is active for one-shot native selection), `Bigger text`
 * and `Smaller text` ([onText]), `Label tile…`, `Title bar color…` ([onColor]), `Program…`
 * ([onProgram], docs/program-plugins.md, "Detection, overrides, and the title bar"), tmux's renames
 * and kills, and `Close tile`. All but `Label tile…`, `Title bar color…`, `Program…`, and `Close
 * tile` act only while [choosable], and `Commands…` and `Select text` also only while [commands].
 * Each item but the text steps closes the menu ([onDone]) first, and the text steps keep it open
 * for the next step. The desktop's tile menu popup shows these items.
 */
@Composable
internal fun TileMenuItems(
    tileId: String,
    title: String,
    windows: List<TerminalWindow>,
    currentWindow: ULong?,
    hostname: String,
    choosable: Boolean,
    onDone: () -> Unit,
    onWindow: (ULong) -> Unit,
    onNewWindow: () -> Unit,
    onCommands: () -> Unit,
    onText: (Boolean) -> Unit,
    onLabel: () -> Unit,
    onManage: (TmuxManageKind) -> Unit,
    onClose: () -> Unit,
    commands: Boolean,
    onReconnect: (() -> Unit)? = null,
    onColor: (() -> Unit)? = null,
    onProgram: (() -> Unit)? = null,
    onExitTmuxMode: (() -> Unit)? = null,
    onSelectText: (() -> Unit)? = null,
    windowPinned: Boolean = false,
    onToggleWindowSizing: (() -> Unit)? = null,
) {
    val resources = LocalResources.current
    val labels = windowLabels(windows, hostname)
    onExitTmuxMode?.let { exitMode ->
        DropdownMenuItem(
            text = { Text(stringResource(R.string.desktop_exit_tmux_mode)) },
            modifier = Modifier.testTag("Exit tmux mode $tileId"),
            onClick = {
                onDone()
                exitMode()
            },
            enabled = choosable,
        )
        HorizontalDivider()
    }
    onReconnect?.let { reconnect ->
        DropdownMenuItem(
            text = { Text(stringResource(R.string.desktop_reconnect_menu)) },
            leadingIcon = { Icon(DrawerIcons.Reconnect, contentDescription = null) },
            modifier = Modifier.testTag("Reconnect tile $tileId"),
            onClick = reconnectAction(onDone, reconnect),
        )
        HorizontalDivider()
    }
    windows.forEach { window ->
        DropdownMenuItem(
            text = { Text(labels.getValue(window.id), maxLines = 2) },
            leadingIcon = {
                if (window.id == currentWindow)
                    Text(stringResource(R.string.desktop_selected_symbol))
            },
            modifier = Modifier.testTag("Choose tmux window ${window.id}"),
            onClick = {
                onDone()
                onWindow(window.id)
            },
            enabled = choosable,
        )
    }
    // With them, a new tmux window in the session, shown in this tile ("+ Win" opens one in a new
    // tile).
    if (windows.isNotEmpty()) {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.desktop_new_window)) },
            leadingIcon = { Text(stringResource(R.string.desktop_add_symbol)) },
            modifier = Modifier.testTag("New window $tileId"),
            onClick = {
                onDone()
                onNewWindow()
            },
            enabled = choosable,
        )
    }
    // The searchable list of this tile's commands.
    DropdownMenuItem(
        text = { Text(stringResource(R.string.desktop_commands_menu)) },
        modifier = Modifier.testTag("Commands $tileId"),
        onClick = {
            onDone()
            onCommands()
        },
        enabled = choosable && commands,
    )
    onSelectText?.let { selectText ->
        DropdownMenuItem(
            text = { Text(stringResource(R.string.desktop_select_text_menu)) },
            modifier = Modifier.testTag("Select text $tileId"),
            onClick = {
                onDone()
                selectText()
            },
            enabled = choosable && commands,
        )
    }
    HorizontalDivider()
    // A step at a time, the menu staying open for the next (a pinch zooms the desktop).
    for ((label, bigger) in
        listOf(
            stringResource(R.string.desktop_bigger_text) to true,
            stringResource(R.string.desktop_smaller_text) to false,
        )) {
        DropdownMenuItem(
            text = { Text(label) },
            modifier = Modifier.testTag("$label $tileId"),
            onClick = { onText(bigger) },
            enabled = choosable,
        )
    }
    onToggleWindowSizing?.let { toggle ->
        val label =
            stringResource(
                if (windowPinned) R.string.desktop_follow_window_size_menu
                else R.string.desktop_fit_to_tile_menu,
            )
        DropdownMenuItem(
            text = { Text(label) },
            modifier = Modifier.testTag("Toggle window sizing $tileId"),
            onClick = {
                onDone()
                toggle()
            },
            enabled = choosable,
        )
    }
    HorizontalDivider()
    DropdownMenuItem(
        text = { Text(stringResource(R.string.desktop_label_tile_menu)) },
        modifier = Modifier.testTag("Label tile $tileId"),
        onClick = {
            onDone()
            onLabel()
        },
    )
    onColor?.let { color ->
        DropdownMenuItem(
            text = { Text(stringResource(R.string.desktop_title_bar_color_menu)) },
            modifier = Modifier.testTag("Title bar color $tileId"),
            onClick = {
                onDone()
                color()
            },
        )
    }
    onProgram?.let { program ->
        DropdownMenuItem(
            text = { Text(stringResource(R.string.desktop_program_menu)) },
            modifier = Modifier.testTag("Program $tileId"),
            onClick = {
                onDone()
                program()
            },
        )
    }
    HorizontalDivider()
    TmuxManageKind.entries.forEach { kind ->
        val label = stringResource(kind.labelId)
        DropdownMenuItem(
            text = { Text(label) },
            modifier = Modifier.testTag("$label $tileId"),
            onClick = manageAction(onDone, onManage, kind),
            enabled = choosable,
        )
    }
    HorizontalDivider()
    DropdownMenuItem(
        text = { Text(stringResource(R.string.desktop_close_tile)) },
        onClick = {
            onDone()
            onClose()
        },
        modifier =
            Modifier.testTag("Close tile $tileId").semantics {
                contentDescription = resources.getString(R.string.desktop_close_named_tile, title)
            },
    )
}

private fun manageAction(
    onDone: () -> Unit,
    onManage: (TmuxManageKind) -> Unit,
    kind: TmuxManageKind,
): () -> Unit = {
    onDone()
    onManage(kind)
}

private fun reconnectAction(onDone: () -> Unit, reconnect: () -> Unit): () -> Unit = {
    onDone()
    reconnect()
}

/** Names a tile with a short prefix for its title; blank clears it. One acknowledged save. */
@Composable
internal fun TileLabelDialog(
    owner: WorkspaceCommands,
    tileId: String,
    current: String?,
    onDismiss: () -> Unit,
) {
    var draft by remember(tileId) { mutableStateOf(current.orEmpty()) }
    var pending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val problem = tileLabelProblem(draft)
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.desktop_label_tile)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.desktop_tile_label_help),
                )
                OutlinedTextField(
                    draft,
                    {
                        draft = it
                        failed = false
                    },
                    Modifier.fillMaxWidth().testTag("Tile label"),
                    label = { Text(stringResource(R.string.desktop_label)) },
                    singleLine = true,
                    isError = problem != null,
                    supportingText = {
                        Text(
                            problem
                                ?: if (failed) stringResource(R.string.desktop_save_label_failed)
                                else "",
                        )
                    },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    pending = true
                    scope.launch {
                        try {
                            if (owner.setLabel(tileId, draft).await()) onDismiss()
                            else failed = true
                        } finally {
                            pending = false
                        }
                    }
                },
                enabled = problem == null && !pending,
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
