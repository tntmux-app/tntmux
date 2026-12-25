package com.tntmux.feature.keys

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.tntmux.core.keyvault.DeviceKeyInfo
import com.tntmux.core.keyvault.KeyStorage
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.ui.RouteScaffold
import com.tntmux.core.ui.described
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun KeyStorage.storageNote(): String =
    when (this) {
        KeyStorage.KEYSTORE -> stringResource(UiR.string.key_hardware)
        KeyStorage.ENCRYPTED -> stringResource(UiR.string.key_encrypted)
    }

/**
 * The app's SSH keys: this phone's own key, with the command that installs it on a host, and the
 * keys imported into the app, each to copy or delete, and Import key….
 */
@Composable
fun SshKeysScreen(
    keys: SshKeysUi,
    keyUses: Map<String, Int>?,
    deviceKey: DeviceKeyInfo?,
    onDeviceKeyInstallCommand: suspend () -> String?,
    actions: SshKeyActions,
    onBack: () -> Unit,
    onDone: (() -> Unit)? = null,
) {
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val copied = remember { mutableStateOf<Int?>(null) }
    // The key whose Delete waits for its confirmation, across a rotation.
    val deleting = rememberSaveable { mutableStateOf<String?>(null) }
    // An earlier visit's failed delete isn't this one's.
    LaunchedEffect(actions, block = clearAction(actions))
    RouteScaffold(
        title = stringResource(UiR.string.ssh_keys),
        onBack = onBack,
        onDone = onDone,
    ) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            copied.value?.let { Text(stringResource(it)) }
            Text(
                stringResource(R.string.keys_device_key),
                style = MaterialTheme.typography.titleMedium,
            )
            // The device key's fingerprint and where it's kept, once it's made; nothing until the
            // hosts say.
            val note =
                when {
                    deviceKey != null ->
                        stringResource(
                            UiR.string.device_key_info,
                            deviceKey.fingerprint,
                            deviceKey.storage.storageNote(),
                        )
                    keyUses != null -> stringResource(R.string.keys_device_key_first_copy)
                    else -> null
                }
            note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            TextButton(
                onClick = copyCommandAction(scope, onDeviceKeyInstallCommand, clipboard, copied),
            ) {
                Text(stringResource(UiR.string.copy_key_install))
            }
            Text(
                stringResource(R.string.keys_imported_keys),
                style = MaterialTheme.typography.titleMedium,
            )
            if (keys.keys.isEmpty())
                Text(
                    stringResource(R.string.keys_no_ssh_keys_imported_yet),
                    style = MaterialTheme.typography.bodySmall,
                )
            for (key in keys.keys) {
                KeyCard(
                    key,
                    copyAction(clipboard, key.publicKey, copied),
                    setAction(deleting, key.id),
                )
            }
            keys.deleteError?.let {
                Text(stringResource(it), color = MaterialTheme.colorScheme.error)
            }
            KeyImport(keys.import, enabled = true, onChoose = NO_CHOICE, actions)
        }
    }
    // A key gone meanwhile takes its confirmation with it.
    keys.keys
        .firstOrNull { it.id == deleting.value }
        ?.let { key ->
            val users = keyUses?.let { it[key.id] ?: 0 }
            DeleteKeyDialog(
                key,
                users,
                deleteAction(actions, deleting, key.id),
                setAction(deleting, null),
            )
        }
}

@Composable
private fun KeyCard(
    key: KeyRow,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(key.label, style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.keys_key_details, key.type, key.fingerprint),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(key.storage.storageNote(), style = MaterialTheme.typography.bodySmall)
            Row {
                TextButton(
                    onClick = onCopy,
                    modifier =
                        Modifier.described(
                            stringResource(R.string.keys_copy_public_key_description, key.label),
                        ),
                ) {
                    Text(stringResource(R.string.keys_copy_public_key))
                }
                TextButton(
                    onClick = onDelete,
                    modifier =
                        Modifier.described(
                            stringResource(R.string.keys_delete_key_description, key.label),
                        ),
                ) {
                    Text(stringResource(R.string.keys_delete_key_action))
                }
            }
        }
    }
}

@Composable
private fun DeleteKeyDialog(
    key: KeyRow,
    /** How many saved hosts sign in with [key]; null while the hosts aren't loaded. */
    users: Int?,
    onDelete: () -> Unit,
    onCancel: () -> Unit,
) {
    AppDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.keys_delete_key_title, key.label)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // Keys from one machine often share a comment, so which key this is.
                Text(stringResource(R.string.keys_key_details, key.type, key.fingerprint))
                Text(
                    when (users) {
                        null -> stringResource(R.string.keys_delete_key_unknown_usage)
                        0 -> stringResource(R.string.keys_delete_key_unused)
                        else -> pluralStringResource(R.plurals.keys_delete_key_users, users, users)
                    },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDelete) { Text(stringResource(UiR.string.delete)) }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(UiR.string.cancel)) }
        },
    )
}

private val NO_CHOICE: (String) -> Unit = {}

private fun clearAction(actions: SshKeyActions): suspend CoroutineScope.() -> Unit = {
    actions.clearDeleteError()
}

private fun copyCommandAction(
    scope: CoroutineScope,
    command: suspend () -> String?,
    clipboard: ClipboardManager,
    copied: MutableState<Int?>,
): () -> Unit = {
    scope.launch {
        val text = command()
        copied.value =
            if (text == null) {
                UiR.string.device_key_unavailable
            } else {
                clipboard.setText(AnnotatedString(text))
                UiR.string.key_install_copied
            }
    }
}

private fun copyAction(
    clipboard: ClipboardManager,
    text: String,
    copied: MutableState<Int?>,
): () -> Unit = {
    clipboard.setText(AnnotatedString(text))
    copied.value = R.string.keys_public_key_copied
}

private fun deleteAction(
    actions: SshKeyActions,
    deleting: MutableState<String?>,
    keyId: String,
): () -> Unit = {
    deleting.value = null
    actions.deleteKey(keyId)
}

private fun <T> setAction(
    state: MutableState<T>,
    value: T,
): () -> Unit = { state.value = value }
