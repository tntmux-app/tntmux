package com.tntmux.feature.desktop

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
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.keysPane
import com.tntmux.programs.PaneFacts
import com.tntmux.programs.ProgramChoice
import com.tntmux.programs.ProgramPlugin
import com.tntmux.programs.TmuxModes

/**
 * The pane Program… is for: its [id], what tmux says of it, its [choice] (null for Automatic), the
 * plugin it's [recognized] as, [choose], which makes a pane's choice, and [exitTmuxMode], which
 * cancels an active tmux mode on the pane. Bound functions on one terminal are equal from frame to
 * frame, so an unchanged pane doesn't redraw.
 */
internal data class ProgramPane(
    val id: ULong,
    val facts: PaneFacts,
    val choice: ProgramChoice?,
    val recognized: ProgramPlugin?,
    val choose: (ULong, ProgramChoice?) -> Unit,
    val exitTmuxMode: () -> Unit,
)

/** [keysPane], what tmux says of it, and its choice, as this terminal has them now. */
internal fun TerminalController.programPane(): ProgramPane? {
    val pane = keysPane() ?: return null
    val panes = programs.panes.value
    return panes.facts[pane]?.let {
        ProgramPane(
            pane,
            it,
            panes.choices[pane],
            programs.detected(pane),
            programs::choose,
            ::exitPaneMode,
        )
    }
}

/**
 * A row of Program…, by [key] (Automatic's `auto`, Off's `off`, or a plugin's id), and the [choice]
 * it makes: null for Automatic.
 */
private class ProgramRow(
    val key: String,
    val label: String,
    val detail: String?,
    val choice: ProgramChoice?,
)

/**
 * Program… (docs/program-plugins.md, "Detection, overrides, and the title bar"): which program
 * plugin a tile's [pane] taking keys gets. Automatic, which shows what was recognized, Off, or any
 * of [plugins], those the tile's controller chooses among. A choice applies at once and holds while
 * that pane's command is unchanged. It waits for tmux to report the pane's program, while [pane] is
 * null, and says so while Settings › Keyboard › Recognize programs is off.
 */
@Composable
internal fun ProgramDialog(
    pane: ProgramPane?,
    plugins: List<ProgramPlugin>,
    saved: SavedPreferences,
    onDismiss: () -> Unit,
) {
    val command = pane?.let { it.facts.command }.orEmpty()
    val recognized = pane?.recognized
    val inTmuxMode = pane?.facts?.inMode == true
    val rowEnabled = pane != null && saved.recognizePrograms && !inTmuxMode
    val resources = LocalResources.current
    val rows =
        listOf(
            ProgramRow(
                "auto",
                stringResource(R.string.desktop_automatic),
                recognized?.label ?: stringResource(R.string.desktop_none_recognised),
                null,
            ),
            ProgramRow(
                "off",
                stringResource(R.string.desktop_off),
                stringResource(R.string.desktop_program_off_detail),
                ProgramChoice(command, null),
            ),
        ) +
            plugins
                .filter { it !== TmuxModes }
                .map { ProgramRow(it.id, it.label, null, ProgramChoice(command, it)) }
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.desktop_program)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when {
                    pane == null -> Text(stringResource(R.string.desktop_waiting_for_pane_program))
                    inTmuxMode ->
                        Text(
                            stringResource(
                                R.string.desktop_program_tmux_mode_help,
                                resources.tmuxModeName(pane.facts.mode),
                            ),
                        )
                    !saved.recognizePrograms ->
                        Text(stringResource(R.string.desktop_program_recognition_off))
                    else -> Text(stringResource(R.string.desktop_program_choice_help))
                }
                Column(Modifier.selectableGroup()) {
                    for (row in rows) {
                        Row(
                            Modifier.fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("Program ${row.key}")
                                .selectable(
                                    row.choice == pane?.choice,
                                    enabled = rowEnabled,
                                    role = Role.RadioButton,
                                ) {
                                    pane!!.choose(pane.id, row.choice)
                                    onDismiss()
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                row.choice == pane?.choice,
                                onClick = null,
                                enabled = rowEnabled,
                            )
                            Column(Modifier.padding(start = 12.dp)) {
                                Text(row.label)
                                row.detail?.let {
                                    Text(
                                        it,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (inTmuxMode) {
                Button(
                    onClick = {
                        pane!!.exitTmuxMode()
                        onDismiss()
                    },
                    modifier = Modifier.testTag("Program exit tmux mode"),
                ) {
                    Text(stringResource(R.string.desktop_exit_tmux_mode))
                }
            } else {
                TextButton(onClick = onDismiss) { Text(stringResource(UiR.string.close)) }
            }
        },
        dismissButton = {
            if (inTmuxMode) {
                TextButton(onClick = onDismiss) { Text(stringResource(UiR.string.close)) }
            }
        },
    )
}
