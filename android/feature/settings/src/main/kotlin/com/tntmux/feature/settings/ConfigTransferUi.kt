package com.tntmux.feature.settings

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.tntmux.core.model.ConfigBackupError
import com.tntmux.core.model.ConfigBackupSummary
import com.tntmux.core.model.ConfigImportMode
import com.tntmux.core.model.ConfigImportOutcome
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.PanelSection
import com.tntmux.core.ui.R as UiR

/** Typed UI failure reasons for configuration export and import. */
sealed interface ConfigTransferFailure {
    data class Backup(val error: ConfigBackupError) : ConfigTransferFailure

    data object ReadFailed : ConfigTransferFailure

    data object WriteFailed : ConfigTransferFailure

    data object ExportFailed : ConfigTransferFailure

    data object ImportFailed : ConfigTransferFailure

    data object NotReady : ConfigTransferFailure
}

/** Last user-visible configuration transfer result shown in Settings. */
sealed interface ConfigTransferStatus {
    data object Exported : ConfigTransferStatus

    data class Imported(val outcome: ConfigImportOutcome) : ConfigTransferStatus

    data class Failed(val reason: ConfigTransferFailure) : ConfigTransferStatus
}

/** Immutable UI state for Settings › Backup & restore. */
data class ConfigTransferUiState(
    val busy: Boolean = false,
    val pendingImport: ConfigBackupSummary? = null,
    val importMode: ConfigImportMode = ConfigImportMode.MERGE,
    val status: ConfigTransferStatus? = null,
)

/** Callbacks sent from Settings › Backup & restore to the host route. */
class ConfigTransferActions(
    val onExport: () -> Unit,
    val onImport: () -> Unit,
    val onSelectImportMode: (ConfigImportMode) -> Unit,
    val onConfirmImport: () -> Unit,
    val onDismissImport: () -> Unit,
)

@Composable
internal fun ConfigTransferSection(
    state: ConfigTransferUiState,
    editable: Boolean,
    actions: ConfigTransferActions,
) {
    val enabled = editable && !state.busy
    val resources = LocalResources.current
    PanelSection(stringResource(R.string.settings_backup_and_restore)) {
        SettingActionRow(
            title = stringResource(R.string.settings_export_config),
            summary = stringResource(R.string.settings_export_config_summary),
            action = stringResource(R.string.settings_export_action),
            enabled = enabled,
            onClick = actions.onExport,
        )
        SettingActionRow(
            title = stringResource(R.string.settings_import_config),
            summary = stringResource(R.string.settings_import_config_summary),
            action = stringResource(R.string.settings_import_action),
            enabled = enabled,
            onClick = actions.onImport,
        )
        state.status?.let { status ->
            Text(
                text = resources.configTransferStatusText(status),
                color =
                    if (status is ConfigTransferStatus.Failed) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
internal fun ConfigImportPreviewDialog(
    summary: ConfigBackupSummary,
    mode: ConfigImportMode,
    busy: Boolean,
    onSelectMode: (ConfigImportMode) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val resources = LocalResources.current
    val extras = resources.configBackupExtras(summary)
    AppDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.settings_import_preview_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text =
                        stringResource(
                            R.string.settings_import_preview_summary,
                            pluralStringResource(
                                R.plurals.settings_config_hosts,
                                summary.hostCount,
                                summary.hostCount,
                            ),
                            pluralStringResource(
                                R.plurals.settings_config_tiles,
                                summary.tileCount,
                                summary.tileCount,
                            ),
                        ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (extras != null) {
                    Text(
                        text = stringResource(R.string.settings_import_preview_extra, extras),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                ImportModeOption(
                    title = stringResource(R.string.settings_import_mode_merge),
                    summary = stringResource(R.string.settings_import_mode_merge_explanation),
                    selected = mode == ConfigImportMode.MERGE,
                    enabled = !busy,
                    onClick = { onSelectMode(ConfigImportMode.MERGE) },
                )
                ImportModeOption(
                    title = stringResource(R.string.settings_import_mode_replace),
                    summary = stringResource(R.string.settings_import_mode_replace_explanation),
                    selected = mode == ConfigImportMode.REPLACE,
                    enabled = !busy,
                    onClick = { onSelectMode(ConfigImportMode.REPLACE) },
                )
                Text(
                    text = stringResource(R.string.settings_import_secrets_notice),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                if (summary.passwordHostCount > 0) {
                    Text(
                        text =
                            pluralStringResource(
                                R.plurals.settings_import_password_hosts_notice,
                                summary.passwordHostCount,
                                summary.passwordHostCount,
                            ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (summary.sshKeyHostCount > 0) {
                    Text(
                        text =
                            pluralStringResource(
                                R.plurals.settings_import_ssh_key_hosts_notice,
                                summary.sshKeyHostCount,
                                summary.sshKeyHostCount,
                            ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = onConfirm, enabled = !busy) {
                Text(
                    stringResource(
                        if (busy) R.string.settings_importing else R.string.settings_import_confirm,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text(stringResource(UiR.string.cancel))
            }
        },
    )
}

@Composable
private fun ImportModeOption(
    title: String,
    summary: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .selectable(
                    selected = selected,
                    enabled = enabled,
                    role = Role.RadioButton,
                    onClick = onClick,
                )
                .semantics(mergeDescendants = true) {}
                .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(Modifier.padding(start = 8.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                summary,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

internal fun Resources.configBackupExtras(summary: ConfigBackupSummary): String? {
    val parts = buildList {
        if (summary.sessionColorCount > 0) {
            add(
                getQuantityString(
                    R.plurals.settings_config_session_colors,
                    summary.sessionColorCount,
                    summary.sessionColorCount,
                ),
            )
        }
        if (summary.macroCount > 0) {
            add(
                getQuantityString(
                    R.plurals.settings_config_macros,
                    summary.macroCount,
                    summary.macroCount,
                ),
            )
        }
        if (summary.shortcutCount > 0) {
            add(
                getQuantityString(
                    R.plurals.settings_shortcuts,
                    summary.shortcutCount,
                    summary.shortcutCount,
                ),
            )
        }
        if (summary.hasCustomExtraKeys) {
            add(getString(R.string.settings_config_custom_extra_keys))
        }
    }
    if (parts.isEmpty()) return null
    return parts.reduce { acc, item -> getString(R.string.settings_config_list_join, acc, item) }
}

internal fun Resources.configTransferStatusText(status: ConfigTransferStatus): String =
    when (status) {
        ConfigTransferStatus.Exported -> getString(R.string.settings_config_exported)
        is ConfigTransferStatus.Imported -> configImportOutcomeText(status.outcome)
        is ConfigTransferStatus.Failed -> configTransferFailureText(status.reason)
    }

private fun Resources.configImportOutcomeText(outcome: ConfigImportOutcome): String {
    val hosts =
        getQuantityString(
            R.plurals.settings_config_hosts,
            outcome.importedHostCount,
            outcome.importedHostCount,
        )
    val tiles =
        getQuantityString(
            R.plurals.settings_config_tiles,
            outcome.importedTileCount,
            outcome.importedTileCount,
        )
    return when (outcome.mode) {
        ConfigImportMode.REPLACE -> getString(R.string.settings_config_replaced, hosts, tiles)
        ConfigImportMode.MERGE ->
            if (outcome.skippedHostCount == 0 && outcome.skippedTileCount == 0) {
                getString(R.string.settings_config_merged, hosts, tiles)
            } else {
                val keptHosts =
                    getQuantityString(
                        R.plurals.settings_config_hosts,
                        outcome.skippedHostCount,
                        outcome.skippedHostCount,
                    )
                val keptTiles =
                    getQuantityString(
                        R.plurals.settings_config_tiles,
                        outcome.skippedTileCount,
                        outcome.skippedTileCount,
                    )
                getString(
                    R.string.settings_config_merged_with_kept,
                    hosts,
                    tiles,
                    keptHosts,
                    keptTiles,
                )
            }
    }
}

private fun Resources.configTransferFailureText(reason: ConfigTransferFailure): String =
    when (reason) {
        is ConfigTransferFailure.Backup ->
            getString(
                when (reason.error) {
                    ConfigBackupError.TOO_LARGE -> R.string.settings_config_error_too_large
                    ConfigBackupError.INVALID_UTF8 -> R.string.settings_config_error_invalid_utf8
                    ConfigBackupError.MALFORMED_JSON ->
                        R.string.settings_config_error_malformed_json
                    ConfigBackupError.UNSUPPORTED_FORMAT ->
                        R.string.settings_config_error_unsupported_format
                    ConfigBackupError.UNSUPPORTED_SCHEMA ->
                        R.string.settings_config_error_unsupported_schema
                    ConfigBackupError.INVALID_HOSTS -> R.string.settings_config_error_invalid_hosts
                    ConfigBackupError.INVALID_WORKSPACE ->
                        R.string.settings_config_error_invalid_workspace
                    ConfigBackupError.INVALID_PREFERENCES ->
                        R.string.settings_config_error_invalid_preferences
                },
            )
        ConfigTransferFailure.ReadFailed -> getString(R.string.settings_config_error_read)
        ConfigTransferFailure.WriteFailed -> getString(R.string.settings_config_error_write)
        ConfigTransferFailure.ExportFailed -> getString(R.string.settings_config_error_export)
        ConfigTransferFailure.ImportFailed -> getString(R.string.settings_config_error_import)
        ConfigTransferFailure.NotReady -> getString(R.string.settings_config_error_not_ready)
    }
