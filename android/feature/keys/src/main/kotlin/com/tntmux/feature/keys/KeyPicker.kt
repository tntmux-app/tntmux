package com.tntmux.feature.keys

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.ui.localized
import java.util.UUID
import kotlinx.coroutines.CoroutineScope

/**
 * An SSH-key host's key: each imported key to choose, where the chosen one is kept, and Import
 * key…, which opens the system's file picker and chooses the key it imports. No [actions]: no
 * import here.
 */
@Composable
fun SshKeyPicker(
    keys: SshKeysUi,
    chosen: String?,
    error: String?,
    enabled: Boolean,
    onChoose: (String) -> Unit,
    actions: KeyImportActions?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (keys.keys.isEmpty())
            Text(
                stringResource(R.string.keys_no_ssh_keys_imported_yet),
                style = MaterialTheme.typography.bodySmall,
            )
        for (key in keys.keys) KeyChoice(
            key,
            key.id == chosen,
            enabled,
            chooseAction(onChoose, key.id),
        )
        keys.keys
            .firstOrNull { it.id == chosen }
            ?.let {
                Text(it.storage.storageNote(), style = MaterialTheme.typography.bodySmall)
            }
        if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
        if (actions != null) KeyImport(keys.import, enabled, onChoose, actions)
    }
}

/**
 * Import key…, an import's refusal, and an encrypted key's passphrase: this screen's own imports
 * only.
 */
@Composable
internal fun KeyImport(
    import: KeyImportUi,
    enabled: Boolean,
    onChoose: (String) -> Unit,
    actions: KeyImportActions,
) {
    // This screen's imports, across a rotation.
    val owner = rememberSaveable { UUID.randomUUID().toString() }
    val files =
        rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument(),
            importChosen(actions, owner, LocalContext.current.contentResolver),
        )
    LaunchedEffect(import, block = settleAction(import, owner, onChoose, actions))
    TextButton(
        onClick = launchAction(files),
        enabled = enabled && (import == KeyImportUi.Idle || import is KeyImportUi.Failed),
    ) {
        Text(
            if (import is KeyImportUi.Working) stringResource(R.string.keys_importing)
            else stringResource(R.string.keys_import_key_action),
        )
    }
    val own = (import as? KeyImportUi.Owned)?.takeIf { it.owner == owner }
    if (own is KeyImportUi.Failed)
        Text(own.message.localized(), color = MaterialTheme.colorScheme.error)
    if (own is KeyImportUi.Passphrase)
        KeyPassphraseDialog(own.wrong, cancelAction(actions, owner), actions)
}

/**
 * What [owner]'s screen does with [import]: choose the key its own import made; end another
 * screen's, which has gone, since one screen imports at a time.
 */
internal fun settle(
    import: KeyImportUi,
    owner: String,
    onChoose: (String) -> Unit,
    actions: KeyImportActions,
) {
    if (import !is KeyImportUi.Owned) return
    if (import.owner != owner) {
        actions.cancelImport(import.owner)
    } else if (import is KeyImportUi.Imported) {
        onChoose(import.keyId)
        actions.importShown()
    }
}

@Composable
private fun KeyChoice(
    key: KeyRow,
    selected: Boolean,
    enabled: Boolean,
    onChoose: () -> Unit,
) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .selectable(
                    selected = selected,
                    enabled = enabled,
                    role = Role.RadioButton,
                    onClick = onChoose,
                )
                .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column {
            Text(key.label)
            Text(
                stringResource(R.string.keys_key_details, key.type, key.fingerprint),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** An encrypted key's passphrase, used once and never kept, not even across a rotation. */
@Composable
private fun KeyPassphraseDialog(
    wrong: Boolean,
    onCancel: () -> Unit,
    actions: KeyImportActions,
) {
    val passphrase = remember { mutableStateOf("") }
    AppDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.keys_key_passphrase)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.keys_passphrase_explanation),
                )
                OutlinedTextField(
                    value = passphrase.value,
                    onValueChange = setter(passphrase),
                    label = { Text(stringResource(R.string.keys_passphrase)) },
                    singleLine = true,
                    isError = wrong,
                    supportingText = if (wrong) WRONG_PASSPHRASE else null,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions =
                        KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false,
                        ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = submitAction(actions, passphrase),
                enabled = passphrase.value.isNotEmpty(),
            ) {
                Text(stringResource(R.string.keys_import))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(UiR.string.cancel)) }
        },
    )
}

private val WRONG_PASSPHRASE: @Composable () -> Unit = {
    Text(stringResource(R.string.keys_wrong_passphrase))
}

/**
 * The file [uri] names, read blocking: at most [MAX_KEY_FILE] bytes, else [KeyFileTooLarge], with
 * nothing read left behind but the bytes returned; and its name, when its provider gives one.
 */
fun readKeyFile(
    resolver: ContentResolver,
    uri: Uri,
): KeyFile {
    val buffer = ByteArray(MAX_KEY_FILE + 1)
    var size = 0
    try {
        val stream = resolver.openInputStream(uri)!!
        try {
            while (size < buffer.size) {
                val read = stream.read(buffer, size, buffer.size - size)
                if (read < 0) break
                size += read
            }
        } finally {
            stream.close()
        }
        if (size > MAX_KEY_FILE) throw KeyFileTooLarge()
        return KeyFile(buffer.copyOf(size), displayName(resolver, uri))
    } finally {
        buffer.fill(0)
    }
}

/**
 * The name [uri]'s provider gives it, if it gives one: a provider that can't is no reason to refuse
 * the key.
 */
private fun displayName(
    resolver: ContentResolver,
    uri: Uri,
): String? =
    try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.let { cursor
            ->
            try {
                if (cursor.moveToFirst()) cursor.getString(0) else null
            } finally {
                cursor.close()
            }
        }
    } catch (_: Exception) {
        null
    }

private fun chooseAction(
    onChoose: (String) -> Unit,
    id: String,
): () -> Unit = { onChoose(id) }

private fun importChosen(
    actions: KeyImportActions,
    owner: String,
    resolver: ContentResolver,
): (Uri?) -> Unit = { uri ->
    if (uri != null) actions.importFile(owner) { readKeyFile(resolver, uri) }
}

private fun launchAction(files: ManagedActivityResultLauncher<Array<String>, Uri?>): () -> Unit = {
    files.launch(arrayOf("*/*"))
}

private fun settleAction(
    import: KeyImportUi,
    owner: String,
    onChoose: (String) -> Unit,
    actions: KeyImportActions,
): suspend CoroutineScope.() -> Unit = { settle(import, owner, onChoose, actions) }

private fun cancelAction(
    actions: KeyImportActions,
    owner: String,
): () -> Unit = { actions.cancelImport(owner) }

private fun submitAction(
    actions: KeyImportActions,
    passphrase: State<String>,
): () -> Unit = { actions.submitPassphrase(passphrase.value) }

private fun <T> setter(state: MutableState<T>): (T) -> Unit = { state.value = it }
