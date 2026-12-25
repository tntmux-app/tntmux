package com.tntmux.feature.settings

import android.content.res.Resources
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.tntmux.core.input.DEFAULT_EXTRA_KEY_ROWS
import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.ExtraKeyCatalog
import com.tntmux.core.input.ExtraKeyGroup
import com.tntmux.core.input.ExtraKeyItem
import com.tntmux.core.input.MacroKey
import com.tntmux.core.input.SavedMacro
import com.tntmux.core.input.canAddMacro
import com.tntmux.core.input.macroLabelProblem
import com.tntmux.core.input.macroTextProblem
import com.tntmux.core.input.macros
import com.tntmux.core.input.moved
import com.tntmux.core.input.rowsOf
import com.tntmux.core.input.toggled
import com.tntmux.core.input.withMacro
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.ui.described
import com.tntmux.core.ui.dismissUnlessPending
import com.tntmux.core.ui.keyDescription
import com.tntmux.core.ui.keyLabel
import com.tntmux.core.workspace.SettingsRepository
import com.tntmux.core.workspace.rowKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private const val KEY_ROW_DP = 40
private const val KEY_MIN_DP = 36

/** The editor's preview of the row: its keys laid out as ExtraKeysRowView lays them out, inert. */
@Composable
private fun ExtraKeysPreview(keys: List<ExtraKeyItem>, rows: Int) {
    val lines = keys.rowsOf(rows)
    // In the row's own colors: the theme's, as the desktop's palette takes them.
    Surface(
        Modifier.fillMaxWidth().described(stringResource(R.string.settings_extra_keys_preview)),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(Modifier.height((KEY_ROW_DP * lines.size).dp)) {
            lines.forEach { line -> KeyRow(line) }
        }
    }
}

@Composable
private fun KeyRow(line: List<ExtraKeyItem>) {
    BoxWithConstraints(Modifier.fillMaxWidth().height(KEY_ROW_DP.dp)) {
        // Equal widths across the screen; a row too long for that scrolls instead.
        val fits = line.size * KEY_MIN_DP <= maxWidth.value
        Row(
            if (fits) Modifier.fillMaxSize()
            else Modifier.fillMaxHeight().horizontalScroll(rememberScrollState()),
        ) {
            line.forEach { item ->
                val width = if (fits) Modifier.weight(1f) else Modifier.width((KEY_MIN_DP + 8).dp)
                KeyCap(
                    LocalResources.current.keyLabel(item),
                    LocalResources.current.keyDescription(item),
                    width.fillMaxHeight(),
                    item is ExtraKey && item.group == ExtraKeyGroup.SYMBOLS,
                )
            }
        }
    }
}

@Composable
private fun KeyCap(label: String, description: String, modifier: Modifier, monospace: Boolean) {
    Box(
        modifier.padding(2.dp).semantics(mergeDescendants = true) {
            contentDescription = description
            role = Role.Button
            disabled()
        },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = .38f),
            maxLines = 1,
            fontFamily = if (monospace) FontFamily.Monospace else null,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

// A macro's label and text as typed: no autocorrect or capitals to turn `ls -l` into `Is -l`.
private val MACRO_KEYBOARD =
    KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false)

/** A macro being written: a new one's, without an [id], or the row's macro with [id]. */
private data class MacroDraft(val id: String?, val label: String, val text: String)

/** Choose and order the row's keys, and write its macros; one acknowledged save. */
@Composable
fun ExtraKeysEditor(settings: SettingsRepository, saved: SavedPreferences, onClose: () -> Unit) {
    val initial = remember { saved.rowKeys() to saved.extraKeyRows }
    val draft = remember { mutableStateOf(initial.first) }
    val rows = remember { mutableStateOf(initial.second) }
    val selected = remember { mutableStateOf<Int?>(null) }
    val macro = remember { mutableStateOf<MacroDraft?>(null) }
    val pending = remember { mutableStateOf(false) }
    val failed = remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val defaults = ExtraKeyCatalog.resolve(null, emptyList())
    val changed = draft.value != initial.first || rows.value != initial.second
    val close = dismissUnlessPending(pending, onClose)
    AppDialog(
        onDismissRequest = close,
        title = { Text(stringResource(UiR.string.extra_keys)) },
        text = {
            Column(
                Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.settings_extra_keys_instructions),
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.settings_rows), Modifier.weight(1f))
                    listOf(1, 2).forEach { count ->
                        FilterChip(
                            selected = rows.value == count,
                            onClick = choose(rows, count),
                            label = {
                                Text(
                                    pluralStringResource(
                                        R.plurals.settings_rows_count,
                                        count,
                                        count,
                                    ),
                                )
                            },
                        )
                    }
                }
                ExtraKeysPreview(draft.value, rows.value)
                Text(
                    stringResource(R.string.settings_your_keys),
                    style = MaterialTheme.typography.titleSmall,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    draft.value.forEachIndexed { index, item ->
                        InputChip(
                            selected = selected.value == index,
                            onClick = select(selected, index),
                            label = { Text(LocalResources.current.keyLabel(item)) },
                            modifier =
                                Modifier.rowKeySemantics(
                                    LocalResources.current,
                                    item,
                                    index,
                                    draft,
                                    selected,
                                ),
                        )
                    }
                }
                selected.value?.let { index ->
                    FlowRow {
                        TextButton(
                            onClick = move(draft, selected, index, -1),
                            enabled = index > 0,
                        ) {
                            Text(stringResource(R.string.settings_move_left))
                        }
                        TextButton(
                            onClick = move(draft, selected, index, 1),
                            enabled = index < draft.value.lastIndex,
                        ) {
                            Text(stringResource(R.string.settings_move_right))
                        }
                        (draft.value[index] as? MacroKey)?.let {
                            TextButton(onClick = editMacro(macro, it.macro)) {
                                Text(stringResource(R.string.settings_edit_macro))
                            }
                        }
                        TextButton(onClick = remove(draft, selected, index)) {
                            Text(stringResource(UiR.string.remove))
                        }
                    }
                }
                ExtraKeyGroup.entries.forEach { group ->
                    Text(
                        stringResource(group.titleResource),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (group == ExtraKeyGroup.MACROS) MacroFields(draft, selected, macro)
                    else
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            ExtraKeyCatalog.all
                                .filter { it.group == group }
                                .forEach { item ->
                                    FilterChip(
                                        selected = item in draft.value,
                                        onClick = toggleIn(draft, selected, item),
                                        label = { Text(LocalResources.current.keyLabel(item)) },
                                        modifier =
                                            Modifier.described(
                                                LocalResources.current.keyDescription(item),
                                            ),
                                    )
                                }
                        }
                }
                TextButton(
                    onClick = reset(draft, rows, selected, defaults),
                    enabled = draft.value != defaults || rows.value != DEFAULT_EXTRA_KEY_ROWS,
                ) {
                    Text(stringResource(R.string.settings_reset_to_defaults))
                }
                if (failed.value)
                    Text(
                        stringResource(R.string.settings_extra_keys_save_failed),
                        color = MaterialTheme.colorScheme.error,
                    )
            }
        },
        confirmButton = {
            // (A macro still being written is finished or discarded first.)
            TextButton(
                onClick =
                    saveKeys(settings, scope, draft.value, rows.value, pending, failed, onClose),
                enabled = changed && !pending.value && macro.value == null,
            ) {
                Text(
                    if (pending.value) stringResource(UiR.string.saving)
                    else stringResource(UiR.string.save),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = close, enabled = !pending.value) {
                Text(stringResource(UiR.string.cancel))
            }
        },
    )
}

/**
 * The row's macros: New macro… (while the row has room) or a selected macro's Edit macro opens a
 * label and the text it types, where a line break is Enter; Add key puts a new one last, Update key
 * changes it.
 */
@Composable
private fun MacroFields(
    draft: MutableState<List<ExtraKeyItem>>,
    selected: MutableState<Int?>,
    macro: MutableState<MacroDraft?>,
) {
    val edit = macro.value
    if (edit == null) {
        TextButton(onClick = editMacro(macro, null), enabled = draft.value.canAddMacro()) {
            Text(stringResource(R.string.settings_new_macro_action))
        }
        return
    }
    val labelProblem = macroLabelProblem(edit.label)
    val textProblem = macroTextProblem(edit.text)
    // (Remembered: a new lambda each recomposition would restart the fields' own updates.)
    val setLabel = remember { macroSetter(macro) { edit, label -> edit.copy(label = label) } }
    val setText = remember { macroSetter(macro) { edit, text -> edit.copy(text = text) } }
    OutlinedTextField(
        edit.label,
        setLabel,
        Modifier.fillMaxWidth().described(stringResource(R.string.settings_macro_label)),
        label = { Text(stringResource(R.string.settings_key_label)) },
        singleLine = true,
        keyboardOptions = MACRO_KEYBOARD,
        supportingText = {
            Text(labelProblem ?: stringResource(R.string.settings_shown_on_the_key))
        },
    )
    OutlinedTextField(
        edit.text,
        setText,
        Modifier.fillMaxWidth().described(stringResource(R.string.settings_macro_text)),
        label = { Text(stringResource(R.string.settings_text_it_types)) },
        minLines = 2,
        keyboardOptions = MACRO_KEYBOARD,
        supportingText = {
            Text(textProblem ?: stringResource(R.string.settings_a_line_break_is_enter))
        },
    )
    Row {
        TextButton(onClick = discardMacro(macro)) {
            Text(stringResource(R.string.settings_discard_macro))
        }
        TextButton(
            onClick = finishMacro(draft, selected, macro),
            enabled = labelProblem == null && textProblem == null,
        ) {
            Text(
                if (edit.id == null) stringResource(R.string.settings_add_key)
                else stringResource(R.string.settings_update_key),
            )
        }
    }
}

/** Opens [existing] (or, with none, a new macro) for writing. */
private fun editMacro(macro: MutableState<MacroDraft?>, existing: SavedMacro?): () -> Unit = {
    macro.value = MacroDraft(existing?.id, existing?.label.orEmpty(), existing?.text.orEmpty())
}

private fun discardMacro(macro: MutableState<MacroDraft?>): () -> Unit = { macro.value = null }

private fun macroSetter(
    macro: MutableState<MacroDraft?>,
    change: (MacroDraft, String) -> MacroDraft,
): (String) -> Unit = { macro.value = change(macro.value!!, it) }

private fun finishMacro(
    draft: MutableState<List<ExtraKeyItem>>,
    selected: MutableState<Int?>,
    macro: MutableState<MacroDraft?>,
): () -> Unit = {
    val edit = macro.value!!
    draft.value = draft.value.withMacro(edit.id, edit.label, edit.text)
    macro.value = null
    selected.value = null
}

private fun choose(rows: MutableState<Int>, count: Int): () -> Unit = { rows.value = count }

private fun select(selected: MutableState<Int?>, index: Int): () -> Unit = {
    selected.value = index.takeUnless { selected.value == it }
}

private fun move(
    draft: MutableState<List<ExtraKeyItem>>,
    selected: MutableState<Int?>,
    index: Int,
    delta: Int,
): () -> Unit = {
    draft.value = draft.value.moved(index, delta)
    selected.value = (index + delta).coerceIn(0, draft.value.lastIndex)
}

private fun remove(
    draft: MutableState<List<ExtraKeyItem>>,
    selected: MutableState<Int?>,
    index: Int,
): () -> Unit = {
    draft.value = draft.value - draft.value[index]
    selected.value = null
}

private fun toggleIn(
    draft: MutableState<List<ExtraKeyItem>>,
    selected: MutableState<Int?>,
    item: ExtraKeyItem,
): () -> Unit = {
    draft.value = draft.value.toggled(item)
    selected.value = null
}

private fun reset(
    draft: MutableState<List<ExtraKeyItem>>,
    rows: MutableState<Int>,
    selected: MutableState<Int?>,
    defaults: List<ExtraKeyItem>,
): () -> Unit = {
    draft.value = defaults
    rows.value = DEFAULT_EXTRA_KEY_ROWS
    selected.value = null
}

/**
 * TalkBack reorders without a separate selection step: Move left, Move right (where possible),
 * Remove.
 */
private fun Modifier.rowKeySemantics(
    resources: Resources,
    item: ExtraKeyItem,
    index: Int,
    draft: MutableState<List<ExtraKeyItem>>,
    selected: MutableState<Int?>,
): Modifier = semantics {
    contentDescription =
        resources.getString(
            R.string.settings_row_key_description,
            resources.keyDescription(item),
            index + 1,
            draft.value.size,
        )
    customActions =
        listOfNotNull(
            CustomAccessibilityAction(resources.getString(R.string.settings_move_left)) {
                    move(draft, selected, index, -1)()
                    true
                }
                .takeIf { index > 0 },
            CustomAccessibilityAction(resources.getString(R.string.settings_move_right)) {
                    move(draft, selected, index, 1)()
                    true
                }
                .takeIf { index < draft.value.lastIndex },
            CustomAccessibilityAction(resources.getString(UiR.string.remove)) {
                remove(draft, selected, index)()
                true
            },
        )
}

private fun saveKeys(
    settings: SettingsRepository,
    scope: CoroutineScope,
    draft: List<ExtraKeyItem>,
    rows: Int,
    pending: MutableState<Boolean>,
    failed: MutableState<Boolean>,
    onClose: () -> Unit,
): () -> Unit = {
    pending.value = true
    failed.value = false
    scope.launch {
        val saved =
            try {
                settings
                    .update {
                        it.copy(
                            extraKeys = ExtraKeyCatalog.idsFor(draft),
                            extraKeyRows = rows,
                            extraKeyMacros = draft.macros(),
                        )
                    }
                    .await()
            } finally {
                pending.value = false
            }
        if (saved) onClose() else failed.value = true
    }
}

private val ExtraKeyGroup.titleResource: Int
    get() =
        when (this) {
            ExtraKeyGroup.MODIFIERS -> R.string.settings_key_group_modifiers
            ExtraKeyGroup.KEYS -> R.string.settings_key_group_keys
            ExtraKeyGroup.NAVIGATION -> R.string.settings_key_group_navigation
            ExtraKeyGroup.FUNCTION -> R.string.settings_key_group_function
            ExtraKeyGroup.SYMBOLS -> R.string.settings_key_group_symbols
            ExtraKeyGroup.ACTIONS -> R.string.settings_key_group_actions
            ExtraKeyGroup.MACROS -> R.string.settings_key_group_macros
        }
