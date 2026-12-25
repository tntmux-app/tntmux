package com.tntmux.feature.desktop

import android.content.res.Resources
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.SavedKeyBinding
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.ui.keyDescription
import com.tntmux.core.ui.shortcutLabel
import com.tntmux.core.workspace.TmuxManageKind
import com.tntmux.core.workspace.manage
import com.tntmux.core.workspace.run

/**
 * A command the palette
 * (`docs/behavior/extra-keys-and-commands.md#command-palette-and-prefix-chords`) offers: a bound
 * action, one of the tile menu's renames or kills, or `Exit tmux mode` while the focused pane is in
 * one of tmux's own modes.
 */
internal sealed interface PaletteCommand {
    class Action(val action: BindingAction) : PaletteCommand

    class Manage(val kind: TmuxManageKind) : PaletteCommand

    data object ExitTmuxMode : PaletteCommand
}

internal fun Resources.commandLabel(command: PaletteCommand): String =
    when (command) {
        is PaletteCommand.Action -> keyDescription(command.action)
        is PaletteCommand.Manage -> getString(command.kind.labelId)
        PaletteCommand.ExitTmuxMode -> getString(R.string.desktop_exit_tmux_mode)
    }

// The palette leaves the keyboard to the drawer, whose label says which way it goes.
private val NOT_LISTED = setOf(BindingAction.PALETTE, BindingAction.KEYBOARD)

/**
 * The palette's commands matching [query] (each of its words appears in a command's name, ignoring
 * case): while a focused tile takes keys ([live]), `Exit tmux mode` when [inTmuxMode], the other
 * bound actions, and its renames and kills.
 */
internal fun Resources.paletteCommands(
    query: String,
    live: Boolean,
    inTmuxMode: Boolean = false,
): List<PaletteCommand> {
    val locale = configuration.locales[0]
    val words = query.lowercase(locale).words()
    val actions = if (live) BindingAction.entries.filter { it !in NOT_LISTED } else emptyList()
    val manage = if (live) TmuxManageKind.entries.map(PaletteCommand::Manage) else emptyList()
    val mode = if (live && inTmuxMode) listOf(PaletteCommand.ExitTmuxMode) else emptyList()
    return (mode + actions.map(PaletteCommand::Action) + manage).filter { command ->
        val title = commandLabel(command).lowercase(locale)
        words.all { it in title }
    }
}

/**
 * The words of [this], split at Kotlin's [Char.isWhitespace] (a no-break space too), which splits
 * the same on the JVM and on Android. (Not a regular expression's `\s`: the JVM's is ASCII's
 * without `(?U)`, a flag Android's ICU rejects, so the palette crashed there on opening.)
 */
private fun String.words(): List<String> = map {
    if (it.isWhitespace()) ' ' else it
}
    .joinToString("")
    .split(' ')
    .filter(String::isNotEmpty)

/**
 * The searchable list of commands: its search takes the keys at once, Enter runs the first match,
 * and a chosen one runs and closes the palette; each shows its shortcut. With nothing to list it
 * says why: no tile to act on while the search is empty, else no match.
 */
@Composable
internal fun CommandPalette(
    shortcuts: List<SavedKeyBinding>,
    live: Boolean,
    inTmuxMode: Boolean = false,
    onCommand: (PaletteCommand) -> Unit,
    onDismiss: () -> Unit,
) {
    val query = remember { mutableStateOf("") }
    val search = remember { FocusRequester() }
    val resources = LocalResources.current
    val commands = resources.paletteCommands(query.value, live, inTmuxMode)
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.desktop_commands)) },
        text = {
            Column(
                Modifier.heightIn(max = 520.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OutlinedTextField(
                    query.value,
                    { query.value = it },
                    Modifier.fillMaxWidth().focusRequester(search).testTag("Command search"),
                    label = { Text(stringResource(R.string.desktop_search)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions =
                        KeyboardActions(onGo = { commands.firstOrNull()?.let(onCommand) }),
                )
                // (In the dialog's own composition, where the field is.)
                LaunchedEffect(Unit) { search.requestFocus() }
                // With nothing typed, an empty list means no tile to act on (a hardware shortcut or
                // prefix opens it unfocused).
                if (commands.isEmpty())
                    Text(
                        if (query.value.isBlank())
                            stringResource(R.string.desktop_no_connected_commands)
                        else stringResource(R.string.desktop_no_command_matches),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    commands.forEach { command ->
                        val label = resources.commandLabel(command)
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable(onClick = run(command, onCommand))
                                .padding(vertical = 12.dp)
                                .testTag("Command $label"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(label, Modifier.weight(1f))
                            (command as? PaletteCommand.Action)
                                ?.let { resources.shortcutLabel(shortcuts, it.action) }
                                ?.let {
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
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(UiR.string.close)) }
        },
    )
}

private fun run(command: PaletteCommand, onCommand: (PaletteCommand) -> Unit): () -> Unit = {
    onCommand(command)
}
