package com.tntmux.feature.settings

import android.content.res.Resources
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.SavedKeyBinding
import com.tntmux.core.input.bound
import com.tntmux.core.input.isModifierKey
import com.tntmux.core.input.isShortcut
import com.tntmux.core.input.takenBy
import com.tntmux.core.input.unbound
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.ui.described
import com.tntmux.core.ui.dismissUnlessPending
import com.tntmux.core.ui.keyDescription
import com.tntmux.core.ui.shortcutLabel
import com.tntmux.core.ui.shortcutModifiers
import com.tntmux.core.workspace.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The hardware keyboard's shortcuts for the bound actions: one per action, set by pressing it; one
 * acknowledged save.
 */
@Composable
fun KeyShortcutsEditor(settings: SettingsRepository, saved: SavedPreferences, onClose: () -> Unit) {
    val initial = remember { saved.keyBindings }
    val draft = remember { mutableStateOf(initial) }
    val recording = remember { mutableStateOf<BindingAction?>(null) }
    val note = remember { mutableStateOf<String?>(null) }
    val pending = remember { mutableStateOf(false) }
    val failed = remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val close = dismissUnlessPending(pending, onClose)
    AppDialog(
        onDismissRequest = close,
        title = { Text(stringResource(UiR.string.keyboard_shortcuts)) },
        text = {
            Column(
                Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    stringResource(R.string.settings_shortcuts_explanation),
                    style = MaterialTheme.typography.bodySmall,
                )
                recording.value?.let { ShortcutRecorder(it, draft, recording, note) }
                note.value?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                BindingAction.entries.forEach { action ->
                    val shortcut = LocalResources.current.shortcutLabel(draft.value, action)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                LocalResources.current.keyDescription(action),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                shortcut ?: stringResource(UiR.string.none),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        TextButton(
                            onClick = record(recording, note, action),
                            enabled = !pending.value,
                            modifier =
                                Modifier.described(
                                    stringResource(
                                        R.string.settings_set_shortcut_description,
                                        LocalResources.current.keyDescription(action),
                                    ),
                                ),
                        ) {
                            Text(stringResource(R.string.settings_set))
                        }
                        TextButton(
                            onClick = clear(draft, recording, note, action),
                            enabled = shortcut != null && !pending.value,
                            modifier =
                                Modifier.described(
                                    stringResource(
                                        UiR.string.clear_shortcut,
                                        LocalResources.current.keyDescription(action),
                                    ),
                                ),
                        ) {
                            Text(stringResource(UiR.string.clear))
                        }
                    }
                }
                if (failed.value)
                    Text(
                        stringResource(R.string.settings_shortcuts_save_failed),
                        color = MaterialTheme.colorScheme.error,
                    )
            }
        },
        confirmButton = {
            TextButton(
                onClick = saveShortcuts(settings, scope, draft.value, pending, failed, onClose),
                enabled = draft.value != initial && !pending.value,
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
 * Waits, focused, for [action]'s shortcut: the next press that may be one. Esc alone stops waiting.
 */
@Composable
private fun ShortcutRecorder(
    action: BindingAction,
    draft: MutableState<List<SavedKeyBinding>>,
    recording: MutableState<BindingAction?>,
    note: MutableState<String?>,
) {
    val focus = remember { FocusRequester() }
    Text(
        stringResource(
            R.string.settings_record_shortcut,
            LocalResources.current.keyDescription(action),
        ),
        color = MaterialTheme.colorScheme.primary,
        modifier =
            Modifier.fillMaxWidth()
                .focusRequester(focus)
                .onPreviewKeyEvent(
                    recordKey(LocalResources.current, action, draft, recording, note),
                )
                .focusable()
                .padding(vertical = 8.dp)
                .described(stringResource(R.string.settings_waiting_for_a_shortcut)),
    )
    LaunchedEffect(action) { focus.requestFocus() }
}

private fun record(
    recording: MutableState<BindingAction?>,
    note: MutableState<String?>,
    action: BindingAction,
): () -> Unit = {
    recording.value = action
    note.value = null
}

private fun clear(
    draft: MutableState<List<SavedKeyBinding>>,
    recording: MutableState<BindingAction?>,
    note: MutableState<String?>,
    action: BindingAction,
): () -> Unit = {
    draft.value = draft.value.unbound(action)
    recording.value = null
    note.value = null
}

/**
 * A press while waiting: a shortcut becomes [action]'s (taken from another action, which the note
 * says), Esc alone stops waiting, a modifier alone waits on, and any other key says what a shortcut
 * needs. Every key stays here but Back, volume and the other system keys, which keep their meaning.
 */
private fun recordKey(
    resources: Resources,
    action: BindingAction,
    draft: MutableState<List<SavedKeyBinding>>,
    recording: MutableState<BindingAction?>,
    note: MutableState<String?>,
): (KeyEvent) -> Boolean = { event ->
    val native = event.nativeKeyEvent
    val key = native.keyCode
    val modifiers = shortcutModifiers(native.metaState)
    if (
        native.action == android.view.KeyEvent.ACTION_DOWN &&
            !isModifierKey(key) &&
            !native.isSystem
    ) {
        when {
            isShortcut(key, modifiers) -> {
                note.value =
                    draft.value.takenBy(action, key, modifiers)?.let {
                        resources.getString(
                            R.string.settings_shortcut_reassigned,
                            resources.shortcutLabel(key, modifiers),
                            resources.keyDescription(it),
                        )
                    }
                draft.value = draft.value.bound(action, key, modifiers)
                recording.value = null
            }
            key == android.view.KeyEvent.KEYCODE_ESCAPE && modifiers == 0 -> recording.value = null
            else ->
                note.value =
                    resources.getString(
                        R.string.settings_shortcut_invalid,
                        resources.shortcutLabel(key, modifiers),
                    )
        }
    }
    !native.isSystem
}

private fun saveShortcuts(
    settings: SettingsRepository,
    scope: CoroutineScope,
    draft: List<SavedKeyBinding>,
    pending: MutableState<Boolean>,
    failed: MutableState<Boolean>,
    onClose: () -> Unit,
): () -> Unit = {
    pending.value = true
    failed.value = false
    scope.launch {
        val saved =
            try {
                settings.update { it.copy(keyBindings = draft) }.await()
            } finally {
                pending.value = false
            }
        if (saved) onClose() else failed.value = true
    }
}
