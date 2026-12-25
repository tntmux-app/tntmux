package com.tntmux.feature.hosts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tntmux.core.discovery.DeviceSuggestion
import com.tntmux.core.keyvault.DeviceKeyInfo
import com.tntmux.core.keyvault.KeyStorage
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.HostDraft
import com.tntmux.core.model.HostField
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.key
import com.tntmux.core.model.toDraft
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.BarColorPicker
import com.tntmux.core.ui.DrawerIcons
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.ui.RouteScaffold
import com.tntmux.core.ui.UiMessage
import com.tntmux.core.ui.described
import com.tntmux.core.ui.localized
import kotlinx.coroutines.launch

@Composable
private fun deviceKeyNote(key: DeviceKeyInfo): String {
    val storage =
        when (key.storage) {
            KeyStorage.KEYSTORE -> stringResource(UiR.string.key_hardware)
            KeyStorage.ENCRYPTED -> stringResource(UiR.string.key_encrypted)
        }
    return stringResource(UiR.string.device_key_info, key.fingerprint, storage)
}

@Composable
fun HostsScreen(
    state: HostsUiState,
    onRetry: () -> Unit,
    onSubmitHost: suspend (HostDraft) -> SaveResult,
    onToggleFavorite: (SavedHost) -> Unit,
    onDeleteHost: suspend (SavedHost) -> SaveResult,
    onDiscover: () -> Unit,
    onSaveToken: suspend (String) -> SaveResult,
    onClearToken: suspend () -> SaveResult,
    onDismissNotice: () -> Unit,
    onOpenSessions: (SavedHost) -> Unit = {},
    onHostSettings: ((SavedHost) -> Unit)? = null,
    onDeviceKeyInstallCommand: suspend () -> String? = { null },
    onShowNotice: (UiMessage) -> Unit = {},
    /** A saved host's editor open from the start, which closing leaves (Edit). */
    edit: HostEdit? = null,
    /** The imported keys the host editor accepts. */
    importedKeyIds: Set<String> = emptySet(),
    /** Screen title; defaults to Connections. */
    title: String? = null,
    /** Open tile counts keyed by host ID, shown as a subtle badge on each host card. */
    openTileCounts: Map<String, Int> = emptyMap(),
    onBack: (() -> Unit)? = null,
    onDone: (() -> Unit)? = null,
    keyPicker: HostKeyPicker,
) {
    val resolvedTitle = title ?: stringResource(R.string.hosts_title)
    RouteScaffold(
        title = resolvedTitle,
        onBack = edit?.onClosed ?: onBack,
        onDone = onDone,
    ) {
        when (state) {
            HostsUiState.Loading ->
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.described(stringResource(R.string.hosts_loading_hosts)),
                    )
                }
            is HostsUiState.Failed ->
                ErrorState(
                    message = state.message.localized(),
                    onRetry = onRetry,
                )
            is HostsUiState.Ready ->
                // A saved host's editor whose host has gone: nothing to edit.
                if (edit != null && state.hosts.firstOrNull { it.id == edit.hostId } == null)
                    GoneHost()
                else
                    HostsContent(
                        state = state,
                        onSubmitHost = onSubmitHost,
                        onToggleFavorite = onToggleFavorite,
                        onDeleteHost = onDeleteHost,
                        onDiscover = onDiscover,
                        onSaveToken = onSaveToken,
                        onClearToken = onClearToken,
                        onDismissNotice = onDismissNotice,
                        onOpenSessions = onOpenSessions,
                        onHostSettings = onHostSettings,
                        onDeviceKeyInstallCommand = onDeviceKeyInstallCommand,
                        onShowNotice = onShowNotice,
                        initialEditor =
                            edit?.let { opened ->
                                state.hosts.first { it.id == opened.hostId }.toDraft()
                            },
                        edit = edit,
                        importedKeyIds = importedKeyIds,
                        openTileCounts = openTileCounts,
                        keyPicker = keyPicker,
                    )
        }
    }
}

/**
 * A saved host's editor opened from a host's sessions screen. Save or Cancel calls [onClosed] to
 * leave it; deleting the host stays on the host list.
 */
class HostEdit(val hostId: String, val onClosed: () -> Unit)

@Composable
private fun GoneHost() {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(UiR.string.host_unavailable),
            style = MaterialTheme.typography.titleLarge,
        )
        Text(
            stringResource(UiR.string.host_removed),
            modifier = Modifier.padding(vertical = 12.dp),
        )
    }
}

@Composable
private fun ErrorState(
    message: String,
    onRetry: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(UiR.string.host_settings_failed),
            style = MaterialTheme.typography.titleLarge,
        )
        Text(message, modifier = Modifier.padding(vertical = 12.dp))
        Button(onClick = onRetry) { Text(stringResource(UiR.string.retry)) }
    }
}

@Composable
private fun HostsContent(
    state: HostsUiState.Ready,
    onSubmitHost: suspend (HostDraft) -> SaveResult,
    onToggleFavorite: (SavedHost) -> Unit,
    onDeleteHost: suspend (SavedHost) -> SaveResult,
    onDiscover: () -> Unit,
    onSaveToken: suspend (String) -> SaveResult,
    onClearToken: suspend () -> SaveResult,
    onDismissNotice: () -> Unit,
    onOpenSessions: (SavedHost) -> Unit,
    onHostSettings: ((SavedHost) -> Unit)?,
    onDeviceKeyInstallCommand: suspend () -> String?,
    onShowNotice: (UiMessage) -> Unit,
    initialEditor: HostDraft?,
    edit: HostEdit?,
    importedKeyIds: Set<String>,
    openTileCounts: Map<String, Int>,
    keyPicker: HostKeyPicker,
) {
    // Saved, so a Cancel lasts while another route covers the list and a draft outlives a rotation.
    var editorDraft by
        rememberSaveable(stateSaver = HostDraftSaver) {
            mutableStateOf(initialEditor)
        }
    var showTokenDialog by remember { mutableStateOf(false) }
    var deletingHost by remember { mutableStateOf<SavedHost?>(null) }
    var deletingBusy by remember { mutableStateOf(false) }
    var deletingError by remember { mutableStateOf<UiMessage?>(null) }
    val scope = rememberCoroutineScope()

    Column(modifier = Modifier.fillMaxSize()) {
        FilledTonalButton(
            onClick = { editorDraft = HostDraft() },
            modifier =
                Modifier.fillMaxWidth()
                    .padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 4.dp)
                    .heightIn(min = 48.dp),
        ) {
            Icon(DrawerIcons.Add, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.hosts_add_host))
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TextButton(
                onClick = onDiscover,
                enabled = state.discovery !is DiscoveryUi.Loading,
            ) {
                Text(stringResource(R.string.hosts_discover))
            }
            TextButton(onClick = { showTokenDialog = true }) {
                Text(
                    if (state.tokenConfigured) stringResource(R.string.hosts_token_configured)
                    else stringResource(R.string.hosts_api_token),
                )
            }
        }

        if (state.notice != null) {
            Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(state.notice.localized(), modifier = Modifier.weight(1f))
                    TextButton(onClick = onDismissNotice) {
                        Text(stringResource(UiR.string.dismiss))
                    }
                }
            }
        }

        DiscoveryStatus(state.discovery) { showTokenDialog = true }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.hosts.isEmpty()) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(18.dp)) {
                            Text(
                                stringResource(R.string.hosts_no_hosts_yet),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                stringResource(R.string.hosts_empty_hosts_description),
                            )
                        }
                    }
                }
            }

            items(state.hosts, key = { "host:${it.id}" }) { host ->
                HostCard(
                    host = host,
                    openTiles = openTileCounts[host.id] ?: 0,
                    onOpenSessions = { onOpenSessions(host) },
                    onEdit = { editorDraft = host.toDraft() },
                    onToggleFavorite = { onToggleFavorite(host) },
                    onHostSettings = onHostSettings?.let { callback -> { callback(host) } },
                    onDelete = {
                        deletingError = null
                        deletingHost = host
                    },
                )
            }

            if (state.suggestions.isNotEmpty()) {
                item {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                    Text(
                        stringResource(R.string.hosts_tailnet_suggestions),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(stringResource(R.string.hosts_tap_add_to_save_a_suggestion))
                }
                items(state.suggestions, key = { "suggestion:${it.address}" }) { suggestion ->
                    SuggestionCard(suggestion) {
                        editorDraft =
                            HostDraft(
                                displayName = suggestion.displayName,
                                address = suggestion.address,
                                authFlavor = AuthFlavor.TAILSCALE_SSH,
                            )
                    }
                }
            }
        }
    }

    deletingHost?.let { target ->
        DeleteHostDialog(
            saving = deletingBusy,
            error = deletingError,
            onDismiss = {
                deletingHost = null
                deletingError = null
            },
            onConfirm = {
                if (deletingBusy) return@DeleteHostDialog
                scope.launch {
                    deletingBusy = true
                    deletingError = null
                    try {
                        when (val result = onDeleteHost(target)) {
                            SaveResult.Saved -> deletingHost = null
                            is SaveResult.Failed -> deletingError = result.message
                        }
                    } finally {
                        deletingBusy = false
                    }
                }
            },
        )
    }

    editorDraft?.let { draft ->
        HostEditorDialog(
            initial = draft,
            onDismiss = {
                editorDraft = null
                edit?.onClosed()
            },
            onSave = onSubmitHost,
            onDeviceKeyInstallCommand = onDeviceKeyInstallCommand,
            deviceKey = state.deviceKey,
            onShowNotice = onShowNotice,
            importedKeyIds = importedKeyIds,
            keyPicker = keyPicker,
            onDelete =
                if (draft.id == null || edit != null) {
                    null
                } else {
                    {
                        val existing = state.hosts.firstOrNull { it.id == draft.id }
                        if (existing == null) {
                            SaveResult.Failed(
                                UiMessage.Resource(R.string.hosts_removed_during_edit),
                            )
                        } else {
                            onDeleteHost(existing)
                        }
                    }
                },
        )
    }

    if (showTokenDialog) {
        TokenDialog(
            configured = state.tokenConfigured,
            onDismiss = { showTokenDialog = false },
            onSave = onSaveToken,
            onClear = onClearToken,
        )
    }
}

@Composable
private fun DiscoveryStatus(
    status: DiscoveryUi,
    openTokenSettings: () -> Unit,
) {
    when (status) {
        DiscoveryUi.Idle -> Unit
        DiscoveryUi.Loading ->
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier =
                        Modifier.width(24.dp)
                            .described(stringResource(R.string.hosts_discovering_tailnet_devices)),
                )
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.hosts_discovering_devices))
            }
        DiscoveryUi.MissingToken ->
            Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.hosts_configure_an_api_token_to_discover_devices),
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = openTokenSettings) {
                        Text(stringResource(UiR.string.settings))
                    }
                }
            }
        is DiscoveryUi.Failed ->
            Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        status.message.localized(),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    // A rejected, expired or unreadable token: replacing it is the fix.
                    if (status.replaceToken)
                        TextButton(onClick = openTokenSettings) {
                            Text(stringResource(UiR.string.settings))
                        }
                }
            }
    }
}

@Composable
private fun HostCard(
    host: SavedHost,
    openTiles: Int,
    onOpenSessions: () -> Unit,
    onEdit: () -> Unit,
    onToggleFavorite: () -> Unit,
    onHostSettings: (() -> Unit)?,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val endpoint = buildString {
        if (host.user != null) append(host.user).append('@')
        append(host.address).append(':').append(host.port)
    }
    val authLabel =
        when (host.authFlavor) {
            AuthFlavor.TAILSCALE_SSH -> stringResource(R.string.hosts_auth_tailscale_label)
            AuthFlavor.PASSWORD -> stringResource(R.string.hosts_auth_password)
            AuthFlavor.SSH_KEY -> stringResource(R.string.hosts_ssh_key)
        }
    val openLabel =
        if (openTiles > 0) stringResource(R.string.hosts_open_tiles, openTiles) else null
    val cardDescription = stringResource(UiR.string.open_sessions, host.displayName)
    val cardState =
        listOfNotNull(
                if (host.favorite) stringResource(UiR.string.favorite) else null,
                openLabel,
                endpoint,
                authLabel,
            )
            .joinToString(", ")
    Card(
        onClick = onOpenSessions,
        modifier =
            Modifier.fillMaxWidth().semantics {
                contentDescription = cardDescription
                stateDescription = cardState
            },
    ) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        if (host.favorite)
                            stringResource(R.string.hosts_favorite_name, host.displayName)
                        else host.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (openLabel != null) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                        ) {
                            Text(
                                openLabel,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }
                Text(
                    endpoint,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    authLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box {
                IconButton(
                    onClick = { menu = true },
                    modifier =
                        Modifier.described(
                            stringResource(R.string.hosts_more_options_for, host.displayName),
                        ),
                ) {
                    Icon(DrawerIcons.More, contentDescription = null)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(UiR.string.edit)) },
                        onClick = {
                            menu = false
                            onEdit()
                        },
                    )
                    if (onHostSettings != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(UiR.string.host_keys)) },
                            onClick = {
                                menu = false
                                onHostSettings()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = {
                            Text(
                                if (host.favorite) stringResource(R.string.hosts_unfavorite)
                                else stringResource(UiR.string.favorite),
                            )
                        },
                        onClick = {
                            menu = false
                            onToggleFavorite()
                        },
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(stringResource(UiR.string.delete)) },
                        onClick = {
                            menu = false
                            onDelete()
                        },
                    )
                }
            }
            Icon(
                DrawerIcons.Next,
                contentDescription = null,
                modifier = Modifier.padding(end = 8.dp).size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DeleteHostDialog(
    saving: Boolean,
    error: UiMessage?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AppDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.hosts_delete_host_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.hosts_delete_host_explanation))
                error?.let { Text(it.localized(), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(onClick = onConfirm, enabled = !saving) {
                Text(
                    if (saving) stringResource(R.string.hosts_deleting_action)
                    else stringResource(R.string.hosts_delete_host_action),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) {
                Text(stringResource(R.string.hosts_keep_host))
            }
        },
    )
}

@Composable
private fun SuggestionCard(
    suggestion: DeviceSuggestion,
    onAdd: () -> Unit,
) {
    Card(
        modifier =
            Modifier.fillMaxWidth()
                .described(
                    stringResource(
                        R.string.hosts_suggested_host_description,
                        suggestion.displayName,
                        suggestion.address,
                    ),
                ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(suggestion.displayName, style = MaterialTheme.typography.titleMedium)
                Text(suggestion.address)
                if (suggestion.os.isNotBlank())
                    Text(suggestion.os, style = MaterialTheme.typography.bodySmall)
            }
            Button(onClick = onAdd) { Text(stringResource(UiR.string.add)) }
        }
    }
}

@Composable
private fun HostEditorDialog(
    initial: HostDraft,
    onDismiss: () -> Unit,
    onSave: suspend (HostDraft) -> SaveResult,
    onDeviceKeyInstallCommand: suspend () -> String?,
    deviceKey: DeviceKeyInfo?,
    onShowNotice: (UiMessage) -> Unit,
    onDelete: (suspend () -> SaveResult)?,
    importedKeyIds: Set<String>,
    keyPicker: HostKeyPicker,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val form = rememberSaveable(initial.id, saver = HostFormStateSaver, init = newHostForm(initial))

    AppDialog(
        onDismissRequest = { if (!form.saving) onDismiss() },
        title = {
            Text(
                if (initial.id == null) stringResource(R.string.hosts_add_host)
                else stringResource(R.string.hosts_edit_host),
            )
        },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                HostField(
                    value = form.draft.displayName,
                    onValueChange = { form.draft = form.draft.copy(displayName = it) },
                    label = stringResource(R.string.hosts_name),
                    error = form.errors[HostField.DISPLAY_NAME],
                )
                HostField(
                    value = form.draft.address,
                    onValueChange = { form.draft = form.draft.copy(address = it) },
                    label = stringResource(R.string.hosts_host_or_magicdns_name),
                    error = form.errors[HostField.ADDRESS],
                )
                HostField(
                    value = form.draft.port,
                    onValueChange = { form.draft = form.draft.copy(port = it) },
                    label = stringResource(R.string.hosts_ssh_port),
                    error = form.errors[HostField.PORT],
                    keyboardType = KeyboardType.Number,
                )
                HostField(
                    value = form.draft.user,
                    onValueChange = { form.draft = form.draft.copy(user = it) },
                    label = stringResource(R.string.hosts_ssh_user),
                    error = form.errors[HostField.USER],
                )

                Text(
                    stringResource(R.string.hosts_authentication),
                    style = MaterialTheme.typography.labelLarge,
                )
                AuthChoice(
                    selected = form.draft.authFlavor == AuthFlavor.TAILSCALE_SSH,
                    label = stringResource(R.string.hosts_auth_tailscale),
                    onSelect = {
                        form.draft = form.draft.copy(authFlavor = AuthFlavor.TAILSCALE_SSH)
                    },
                )
                AuthChoice(
                    selected = form.draft.authFlavor == AuthFlavor.PASSWORD,
                    label = stringResource(R.string.hosts_auth_password),
                    onSelect = { form.draft = form.draft.copy(authFlavor = AuthFlavor.PASSWORD) },
                )
                AuthChoice(
                    selected = form.draft.authFlavor == AuthFlavor.SSH_KEY,
                    label = stringResource(R.string.hosts_ssh_key),
                    onSelect = { form.draft = form.draft.copy(authFlavor = AuthFlavor.SSH_KEY) },
                )
                if (form.draft.authFlavor == AuthFlavor.SSH_KEY) {
                    keyPicker.show(
                        chosen = form.draft.keyId,
                        error = form.errors[HostField.SSH_KEY],
                        enabled = !form.saving,
                        onChoose = { form.draft = form.draft.copy(keyId = it) },
                    )
                }
                if (form.draft.authFlavor == AuthFlavor.PASSWORD) {
                    HostField(
                        value = form.draft.password,
                        onValueChange = { form.draft = form.draft.copy(password = it) },
                        label = stringResource(R.string.hosts_ssh_password),
                        error = form.errors[HostField.PASSWORD],
                        secret = form.passwordShown,
                        supportingText =
                            if (form.draft.passwordSaved && form.draft.password.isEmpty()) {
                                stringResource(
                                    R.string.hosts_leave_blank_to_keep_the_saved_password,
                                )
                            } else {
                                null
                            },
                    )
                    TextButton(
                        onClick = {
                            scope.launch {
                                val command = onDeviceKeyInstallCommand()
                                if (command == null) {
                                    onShowNotice(
                                        UiMessage.Resource(UiR.string.device_key_unavailable),
                                    )
                                } else {
                                    clipboard.setText(AnnotatedString(command))
                                    onShowNotice(
                                        UiMessage.Resource(UiR.string.key_install_copied),
                                    )
                                }
                            }
                        },
                        enabled = !form.saving,
                    ) {
                        Text(stringResource(UiR.string.copy_key_install))
                    }
                    // The device key's fingerprint and where it's kept, once it exists.
                    deviceKey?.let { key ->
                        Text(deviceKeyNote(key), style = MaterialTheme.typography.bodySmall)
                    }
                }
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .toggleable(
                                value = form.draft.favorite,
                                role = Role.Checkbox,
                                onValueChange = { form.draft = form.draft.copy(favorite = it) },
                            )
                            .semantics(mergeDescendants = true) {},
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = form.draft.favorite,
                        onCheckedChange = null,
                    )
                    Text(stringResource(UiR.string.favorite))
                }
                BarColorPicker(
                    form.draft.barColor,
                    { form.draft = form.draft.copy(barColor = it) },
                    form.errors[HostField.BAR_COLOR],
                )
                form.saveError?.let { SaveError(it.localized()) }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    scope.launch { form.save(onSave, onDismiss, importedKeyIds) }
                },
                enabled = !form.saving,
            ) {
                Text(
                    if (form.saving) stringResource(UiR.string.saving)
                    else stringResource(UiR.string.save),
                )
            }
        },
        dismissButton = {
            Row {
                if (onDelete != null) {
                    TextButton(
                        onClick = { form.confirmingDelete = true },
                        enabled = !form.saving,
                    ) {
                        Text(stringResource(UiR.string.delete))
                    }
                }
                TextButton(onClick = onDismiss, enabled = !form.saving) {
                    Text(stringResource(UiR.string.cancel))
                }
            }
        },
    )

    if (form.confirmingDelete && onDelete != null) {
        DeleteHostDialog(
            saving = form.saving,
            error = null,
            onDismiss = { form.confirmingDelete = false },
            onConfirm = { scope.launch { form.delete(onDelete, onDismiss) } },
        )
    }
}

/**
 * A save's failure, under the whole form, brought into view: the form may be scrolled away from it.
 */
@Composable
private fun SaveError(text: String) {
    val requester = remember { BringIntoViewRequester() }
    LaunchedEffect(text) { requester.bringIntoView() }
    Text(text, Modifier.bringIntoViewRequester(requester), color = MaterialTheme.colorScheme.error)
}

/**
 * One of the host form's fields. A [secret] one (the SSH password, its state whether it's shown) is
 * masked, so neither the screen nor accessibility services show it, with an eye to show it while
 * checking what was typed; the keyboard is told it's a password either way, so it neither suggests
 * nor learns it.
 */
@Composable
private fun HostField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    error: String?,
    keyboardType: KeyboardType = KeyboardType.Text,
    secret: MutableState<Boolean>? = null,
    supportingText: String? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        isError = error != null,
        supportingText =
            when {
                error != null -> {
                    { Text(error) }
                }
                supportingText != null -> {
                    { Text(supportingText) }
                }
                else -> null
            },
        visualTransformation =
            if (secret?.value == false) PasswordVisualTransformation()
            else VisualTransformation.None,
        trailingIcon = secret?.let { shown -> { SecretToggle(shown) } },
        keyboardOptions =
            KeyboardOptions(
                keyboardType = if (secret != null) KeyboardType.Password else keyboardType,
                autoCorrectEnabled = secret == null,
            ),
        modifier = Modifier.fillMaxWidth(),
    )
}

/** A secret field's eye: Show password, then Hide password. */
@Composable
private fun SecretToggle(shown: MutableState<Boolean>) {
    IconButton(onClick = toggle(shown)) {
        Icon(
            if (shown.value) DrawerIcons.Hide else DrawerIcons.Show,
            contentDescription =
                if (shown.value) stringResource(R.string.hosts_hide_password)
                else stringResource(R.string.hosts_show_password),
        )
    }
}

private fun toggle(state: MutableState<Boolean>): () -> Unit = { state.value = !state.value }

@Composable
private fun AuthChoice(
    selected: Boolean,
    label: String,
    onSelect: () -> Unit,
) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .selectable(
                    selected = selected,
                    role = Role.RadioButton,
                    onClick = onSelect,
                )
                .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label)
    }
}

@Composable
private fun TokenDialog(
    configured: Boolean,
    onDismiss: () -> Unit,
    onSave: suspend (String) -> SaveResult,
    onClear: suspend () -> SaveResult,
) {
    val scope = rememberCoroutineScope()
    val form = remember { TokenFormState() }
    AppDialog(
        onDismissRequest = { if (!form.saving) onDismiss() },
        title = { Text(stringResource(R.string.hosts_tailscale_api_token)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.hosts_token_explanation),
                )
                if (configured) {
                    Text(stringResource(R.string.hosts_a_token_is_configured_its_value_is_never))
                }
                OutlinedTextField(
                    value = form.token,
                    onValueChange = { form.token = it },
                    label = {
                        Text(
                            if (configured) stringResource(R.string.hosts_replacement_token)
                            else stringResource(R.string.hosts_api_token),
                        )
                    },
                    keyboardOptions =
                        KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false,
                        ),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                form.saveError?.let {
                    Text(text = it.localized(), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    scope.launch { form.save(onSave, onDismiss) }
                },
                enabled = form.canSave,
            ) {
                Text(
                    if (form.saving) stringResource(UiR.string.saving)
                    else stringResource(UiR.string.save),
                )
            }
        },
        dismissButton = {
            Row {
                if (configured) {
                    TextButton(
                        onClick = {
                            scope.launch { form.clear(onClear, onDismiss) }
                        },
                        enabled = !form.saving,
                    ) {
                        Text(stringResource(UiR.string.clear))
                    }
                }
                TextButton(onClick = onDismiss, enabled = !form.saving) {
                    Text(stringResource(UiR.string.cancel))
                }
            }
        },
    )
}
