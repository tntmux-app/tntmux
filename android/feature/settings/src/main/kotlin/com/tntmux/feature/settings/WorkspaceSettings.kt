package com.tntmux.feature.settings

import android.content.res.Resources
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.tntmux.core.input.rowsOf
import com.tntmux.core.model.MAX_OFFSCREEN_RELEASE_SECONDS
import com.tntmux.core.model.MAX_REDUCED_FPS
import com.tntmux.core.model.MAX_SLOP_COLUMNS
import com.tntmux.core.model.MIN_VIEWPORT_AREA_PERCENT
import com.tntmux.core.model.OUTPUT_CAP_FPS
import com.tntmux.core.model.SavedFrameRates
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.SavedWindowSizing
import com.tntmux.core.model.WindowSizingMode
import com.tntmux.core.ui.PanelBody
import com.tntmux.core.ui.PanelSection
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.ui.described
import com.tntmux.core.workspace.SettingsRepository
import com.tntmux.core.workspace.rowKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** App-wide workspace preferences, Support, and About. */
@Composable
fun WorkspaceSettingsScreen(
    settings: SettingsRepository,
    onEditKeys: () -> Unit,
    onEditShortcuts: () -> Unit,
    onSupport: () -> Unit,
    onAbout: () -> Unit,
    onSshKeys: () -> Unit,
    configTransfer: ConfigTransferUiState = ConfigTransferUiState(),
    configTransferActions: ConfigTransferActions? = null,
) {
    val state by settings.state.collectAsState()
    val preferencePending = remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val editable = state.editable && !preferencePending.value
    PanelBody {
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        PanelSection(stringResource(R.string.settings_tiles)) {
            SettingSwitch(
                stringResource(R.string.settings_scale_tiles),
                stringResource(R.string.settings_resize_explanation),
                state.preferences.scaleTilesOnResize,
                editable,
                preferenceAction(settings, scope, preferencePending) { on: Boolean ->
                    copy(scaleTilesOnResize = on)
                },
            )
            SettingSwitch(
                stringResource(R.string.settings_snap_tiles),
                stringResource(R.string.settings_snap_tiles_explanation),
                state.preferences.snapTilesOnMove,
                editable,
                preferenceAction(settings, scope, preferencePending) { on: Boolean ->
                    copy(snapTilesOnMove = on)
                },
            )
            SettingSwitch(
                stringResource(R.string.settings_whole_pixel_rows),
                stringResource(R.string.settings_whole_pixel_rows_explanation),
                state.preferences.wholePixelRows,
                editable,
                preferenceAction(settings, scope, preferencePending) { on: Boolean ->
                    copy(wholePixelRows = on)
                },
            )
            WindowSizingSettings(
                state.preferences.windowSizing,
                editable,
                preferenceAction(settings, scope, preferencePending) {
                    transform: (SavedWindowSizing) -> SavedWindowSizing ->
                    copy(windowSizing = transform(windowSizing))
                },
            )
        }
        PanelSection(stringResource(R.string.settings_battery)) {
            SettingSwitch(
                stringResource(R.string.settings_limit_output_rate, OUTPUT_CAP_FPS.toInt()),
                stringResource(R.string.settings_battery_explanation),
                state.preferences.limitOutputFrameRate,
                editable,
                preferenceAction(settings, scope, preferencePending) { on: Boolean ->
                    copy(limitOutputFrameRate = on)
                },
            )
        }
        PanelSection(stringResource(R.string.settings_accessibility)) {
            SettingSwitch(
                stringResource(R.string.settings_terminal_text_for_all_accessibility_services),
                stringResource(R.string.settings_accessibility_explanation),
                state.preferences.terminalTextForAllAccessibility,
                editable,
                preferenceAction(settings, scope, preferencePending) { on: Boolean ->
                    copy(terminalTextForAllAccessibility = on)
                },
            )
        }
        PanelSection(stringResource(R.string.settings_keyboard)) {
            SettingActionRow(
                title = stringResource(UiR.string.extra_keys),
                summary =
                    LocalResources.current.extraKeysSummary(
                        state.preferences.takeIf { state.loaded },
                    ),
                action = stringResource(R.string.settings_edit_action),
                enabled = state.editable,
                onClick = onEditKeys,
            )
            SettingSwitch(
                stringResource(R.string.settings_keys_without_keyboard),
                stringResource(R.string.settings_hidden_keyboard_explanation),
                state.preferences.keysWithoutKeyboard,
                editable,
                preferenceAction(settings, scope, preferencePending) { on: Boolean ->
                    copy(keysWithoutKeyboard = on)
                },
            )
            SettingSwitch(
                stringResource(R.string.settings_show_extra_keys_edit_button),
                stringResource(R.string.settings_show_extra_keys_edit_button_explanation),
                state.preferences.showExtraKeysEditButton,
                editable,
                preferenceAction(settings, scope, preferencePending) { on: Boolean ->
                    copy(showExtraKeysEditButton = on)
                },
            )
            SettingActionRow(
                title = stringResource(UiR.string.keyboard_shortcuts),
                summary =
                    LocalResources.current.keyShortcutsSummary(
                        state.preferences.takeIf { state.loaded },
                    ),
                action = stringResource(R.string.settings_edit_action),
                enabled = state.editable,
                onClick = onEditShortcuts,
            )
            SettingSwitch(
                stringResource(R.string.settings_keyboard_suggestions),
                stringResource(R.string.settings_suggestions_explanation),
                state.preferences.keyboardSuggestions,
                editable,
                preferenceAction(settings, scope, preferencePending) { on: Boolean ->
                    copy(keyboardSuggestions = on)
                },
            )
            SettingSwitch(
                stringResource(R.string.settings_recognize_programs),
                stringResource(R.string.settings_recognition_explanation),
                state.preferences.recognizePrograms,
                editable,
                preferenceAction(settings, scope, preferencePending) { on: Boolean ->
                    copy(recognizePrograms = on)
                },
            )
        }
        PanelSection(stringResource(UiR.string.ssh_keys)) {
            SettingActionRow(
                title = stringResource(R.string.settings_manage_keys),
                summary = stringResource(R.string.settings_keys_explanation),
                action = stringResource(R.string.settings_open_action),
                onClick = onSshKeys,
            )
        }
        if (configTransferActions != null) {
            ConfigTransferSection(
                state = configTransfer,
                editable = state.editable,
                actions = configTransferActions,
            )
        }
        FrameRateSettings(
            state.preferences,
            editable,
            preferenceAction(settings, scope, preferencePending) { on: Boolean ->
                copy(showFrameRateClasses = on)
            },
            // Each step applies to the newest saved rates, so steps never undo one another.
            preferenceAction(settings, scope, preferencePending) {
                transform: (SavedFrameRates) -> SavedFrameRates ->
                copy(tileFrameRates = transform(tileFrameRates))
            },
        )
        PanelSection(stringResource(R.string.settings_support)) {
            SettingActionRow(
                title = stringResource(R.string.settings_support_diagnostics_title),
                summary = stringResource(R.string.settings_support_explanation),
                action = stringResource(R.string.settings_open_action),
                onClick = onSupport,
            )
        }
        PanelSection(stringResource(UiR.string.about)) {
            SettingActionRow(
                title = stringResource(R.string.settings_about_tntmux),
                summary = stringResource(R.string.settings_about_explanation),
                action = stringResource(R.string.settings_open_action),
                onClick = onAbout,
            )
        }
    }
    val pendingImport = configTransfer.pendingImport
    if (configTransferActions != null && pendingImport != null) {
        ConfigImportPreviewDialog(
            summary = pendingImport,
            mode = configTransfer.importMode,
            busy = configTransfer.busy,
            onSelectMode = configTransferActions.onSelectImportMode,
            onConfirm = configTransferActions.onConfirmImport,
            onDismiss = configTransferActions.onDismissImport,
        )
    }
}

/** The steps the slowed rate moves through. */
private val REDUCED_FPS_STEPS = listOf(1, 2, 5, 10, 15, 20, 30)

/** The steps the adaptive off-screen pin release delay moves through, in seconds. */
private val OFFSCREEN_RELEASE_STEPS = listOf(0, 15, 30, 60, 120, 300, 600)

/** Settings › Tiles: multi-client tmux window-sizing mode and adaptive thresholds. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WindowSizingSettings(
    sizing: SavedWindowSizing,
    enabled: Boolean,
    update: ((SavedWindowSizing) -> SavedWindowSizing) -> Unit,
) {
    Column {
        Text(
            stringResource(R.string.settings_window_sizing),
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(
            stringResource(
                when (sizing.mode) {
                    WindowSizingMode.ALWAYS_PINNED ->
                        R.string.settings_window_sizing_always_pinned_explanation
                    WindowSizingMode.ADAPTIVE ->
                        R.string.settings_window_sizing_adaptive_explanation
                    WindowSizingMode.FOCUS_ONLY ->
                        R.string.settings_window_sizing_focus_only_explanation
                },
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(top = 8.dp),
        ) {
            for ((mode, labelId) in
                listOf(
                    WindowSizingMode.ALWAYS_PINNED to R.string.settings_window_sizing_always_pinned,
                    WindowSizingMode.ADAPTIVE to R.string.settings_window_sizing_adaptive,
                    WindowSizingMode.FOCUS_ONLY to R.string.settings_window_sizing_focus_only,
                )) {
                val label = stringResource(labelId)
                FilterChip(
                    selected = sizing.mode == mode,
                    onClick = { update { it.copy(mode = mode) } },
                    enabled = enabled,
                    label = { Text(label) },
                    modifier = Modifier.described(label),
                )
            }
        }
        if (sizing.mode == WindowSizingMode.ADAPTIVE) {
            SettingStepper(
                stringResource(R.string.settings_window_sizing_pin_share),
                stringResource(R.string.settings_percentage, sizing.minViewportAreaPercent),
                enabled,
                sizing.minViewportAreaPercent > MIN_VIEWPORT_AREA_PERCENT,
                sizing.minViewportAreaPercent < 100,
                { update { it.copy(minViewportAreaPercent = it.minViewportAreaPercent - 5) } },
                { update { it.copy(minViewportAreaPercent = it.minViewportAreaPercent + 5) } },
            )
            val seconds = sizing.offscreenReleaseSeconds
            SettingStepper(
                stringResource(R.string.settings_window_sizing_offscreen_release),
                if (seconds == 0) stringResource(R.string.settings_window_sizing_immediate)
                else stringResource(R.string.settings_seconds, seconds),
                enabled,
                OFFSCREEN_RELEASE_STEPS.any { it < seconds },
                OFFSCREEN_RELEASE_STEPS.any { it > seconds },
                {
                    update {
                        it.copy(
                            offscreenReleaseSeconds =
                                (OFFSCREEN_RELEASE_STEPS.filter { step ->
                                        step < it.offscreenReleaseSeconds
                                    } + 0)
                                    .max(),
                        )
                    }
                },
                {
                    update {
                        it.copy(
                            offscreenReleaseSeconds =
                                (OFFSCREEN_RELEASE_STEPS.filter { step ->
                                        step > it.offscreenReleaseSeconds
                                    } + MAX_OFFSCREEN_RELEASE_SECONDS)
                                    .min(),
                        )
                    }
                },
            )
        }
    }
}

/**
 * Settings › Developer: the watched-tile rule's parameters (docs/rendering.md, "Frame rates by what
 * is watched"), tweakable to judge how it feels, and the overlay that shows each tile's class.
 */
@Composable
private fun FrameRateSettings(
    saved: SavedPreferences?,
    enabled: Boolean,
    onShowClasses: (Boolean) -> Unit,
    update: ((SavedFrameRates) -> SavedFrameRates) -> Unit,
) {
    val rates = saved?.tileFrameRates ?: SavedFrameRates()
    PanelSection(stringResource(R.string.settings_developer)) {
        // Each change applies to the newest saved rates, which writes keep in range.
        SettingSwitch(
            stringResource(R.string.settings_slow_tiles_nobody_watches),
            stringResource(R.string.settings_slow_tiles_explanation),
            rates.enabled,
            enabled,
            { on -> update { it.copy(enabled = on) } },
        )
        val tuning = enabled && rates.enabled
        SettingStepper(
            stringResource(R.string.settings_left_edge_allowance),
            pluralStringResource(
                R.plurals.settings_columns,
                rates.leftSlopColumns,
                rates.leftSlopColumns,
            ),
            tuning,
            rates.leftSlopColumns > 0,
            rates.leftSlopColumns < MAX_SLOP_COLUMNS,
            { update { it.copy(leftSlopColumns = it.leftSlopColumns - 1) } },
            { update { it.copy(leftSlopColumns = it.leftSlopColumns + 1) } },
        )
        SettingStepper(
            stringResource(R.string.settings_visible_area),
            stringResource(R.string.settings_percentage, rates.minVisibleAreaPercent),
            tuning,
            rates.minVisibleAreaPercent > 0,
            rates.minVisibleAreaPercent < 100,
            { update { it.copy(minVisibleAreaPercent = it.minVisibleAreaPercent - 5) } },
            { update { it.copy(minVisibleAreaPercent = it.minVisibleAreaPercent + 5) } },
        )
        val fps = rates.reducedFps
        SettingStepper(
            stringResource(R.string.settings_slowed_rate),
            stringResource(R.string.settings_fps, fps),
            tuning,
            REDUCED_FPS_STEPS.any { it < fps },
            REDUCED_FPS_STEPS.any { it > fps },
            {
                update {
                    it.copy(
                        reducedFps =
                            (REDUCED_FPS_STEPS.filter { step -> step < it.reducedFps } + 1).max(),
                    )
                }
            },
            {
                update {
                    it.copy(
                        reducedFps =
                            (REDUCED_FPS_STEPS.filter { step -> step > it.reducedFps } +
                                    MAX_REDUCED_FPS)
                                .min(),
                    )
                }
            },
        )
        SettingSwitch(
            stringResource(R.string.settings_show_frame_rate_classes),
            stringResource(R.string.settings_frame_rate_classes_explanation),
            saved?.showFrameRateClasses == true,
            enabled,
            onShowClasses,
        )
    }
}

@Composable
internal fun SettingSwitch(
    title: String,
    summary: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val titleColor =
        if (enabled) Color.Unspecified else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(MaterialTheme.shapes.small)
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = onChange,
                )
                .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, color = titleColor, style = MaterialTheme.typography.bodyLarge)
            Text(
                summary,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
        )
    }
}

@Composable
internal fun SettingActionRow(
    title: String,
    summary: String,
    action: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val disabledColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(MaterialTheme.shapes.small)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(
                title,
                color = if (enabled) Color.Unspecified else disabledColor,
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                summary,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Text(
            action,
            color = if (enabled) MaterialTheme.colorScheme.primary else disabledColor,
            style = MaterialTheme.typography.labelLarge,
            modifier =
                Modifier.clearAndSetSemantics {}.padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun SettingStepper(
    title: String,
    value: String,
    enabled: Boolean,
    canLower: Boolean,
    canRaise: Boolean,
    onLower: () -> Unit,
    onRaise: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        TextButton(
            onClick = onLower,
            enabled = enabled && canLower,
            modifier = Modifier.described(stringResource(R.string.settings_lower_setting, title)),
        ) {
            Text(stringResource(R.string.settings_decrease))
        }
        Text(
            value,
            Modifier.described(stringResource(R.string.settings_setting_value, title, value)),
        )
        TextButton(
            onClick = onRaise,
            enabled = enabled && canRaise,
            modifier = Modifier.described(stringResource(R.string.settings_raise_setting, title)),
        ) {
            Text(stringResource(R.string.settings_increase))
        }
    }
}

// Like desktop actions, bind the current settings without redundant composable callback
// memoization.
private fun <T> preferenceAction(
    settings: SettingsRepository,
    scope: CoroutineScope,
    pending: MutableState<Boolean>,
    edit: SavedPreferences.(T) -> SavedPreferences,
): (T) -> Unit = { value ->
    pending.value = true
    scope.launch {
        try {
            settings.update { it.edit(value) }.await()
        } finally {
            pending.value = false
        }
    }
}

internal fun Resources.extraKeysSummary(saved: SavedPreferences?): String {
    if (saved == null) return getString(R.string.settings_unavailable_until_loaded)
    val keys = saved.rowKeys()
    val rows = keys.rowsOf(saved.extraKeyRows).size
    return getQuantityString(
        R.plurals.settings_keys_in_rows,
        keys.size,
        keys.size,
        getQuantityString(R.plurals.settings_rows_count, rows, rows),
    )
}

internal fun Resources.keyShortcutsSummary(saved: SavedPreferences?): String {
    val count = saved?.keyBindings.orEmpty().size
    return if (count == 0) getString(R.string.settings_shortcuts_none)
    else getQuantityString(R.plurals.settings_shortcuts, count, count)
}
