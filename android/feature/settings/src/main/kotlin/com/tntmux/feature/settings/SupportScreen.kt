package com.tntmux.feature.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.PanelBody
import com.tntmux.core.ui.PanelSection
import com.tntmux.core.ui.R as UiR

/** Summary of a locally captured crash report shown in Settings › Support. */
class RecentCrashItem(
    val id: String,
    val label: String,
    val detail: String,
    val sent: Boolean = false,
)

/**
 * Non-intrusive next-launch prompt shown when a previous process exited with a captured crash or
 * ANR. Offers to review and share the local report or dismiss it.
 */
@Composable
fun CrashPromptDialog(
    crash: RecentCrashItem,
    onViewAndShare: () -> Unit,
    onDismiss: () -> Unit,
) {
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_crash_prompt_title)) },
        text = {
            Text(
                stringResource(
                    R.string.settings_crash_prompt_body,
                    "${crash.label} (${crash.detail})",
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(onClick = onViewAndShare) {
                Text(stringResource(R.string.settings_crash_prompt_view))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(UiR.string.dismiss)) }
        },
    )
}

/**
 * Settings › Support: diagnostic summary copy, bug-report preview and export, optional automatic
 * crash reporting when configured in this build, and recent local crash reports.
 */
@Composable
fun SupportScreen(
    onCopyDiagnostics: () -> Unit,
    onExportBugReport: () -> Unit,
    recentCrashes: List<RecentCrashItem>,
    onOpenCrashReport: (String) -> Unit,
    autoSendCrashReports: Boolean = false,
    autoSendEditable: Boolean = false,
    onAutoSendCrashReportsChange: ((Boolean) -> Unit)? = null,
    error: String? = null,
) {
    PanelBody {
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        PanelSection(stringResource(R.string.settings_support_diagnostics_title)) {
            Text(
                stringResource(R.string.settings_support_summary),
                style = MaterialTheme.typography.bodyMedium,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onCopyDiagnostics) {
                    Text(stringResource(R.string.settings_copy_diagnostics))
                }
                TextButton(onClick = onExportBugReport) {
                    Text(stringResource(R.string.settings_export_bug_report))
                }
            }
        }
        if (onAutoSendCrashReportsChange != null) {
            PanelSection(stringResource(R.string.settings_crash_reporting)) {
                SettingSwitch(
                    title = stringResource(R.string.settings_auto_send_crash_reports),
                    summary = stringResource(R.string.settings_auto_send_crash_reports_explanation),
                    checked = autoSendCrashReports,
                    enabled = autoSendEditable,
                    onChange = onAutoSendCrashReportsChange,
                )
            }
        }
        if (recentCrashes.isNotEmpty()) {
            PanelSection(stringResource(R.string.settings_recent_crashes)) {
                recentCrashes.forEach { crash ->
                    Row(
                        modifier =
                            Modifier.fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clip(MaterialTheme.shapes.small)
                                .clickable(role = Role.Button) { onOpenCrashReport(crash.id) }
                                .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(
                                if (crash.sent) R.string.settings_crash_row_sent
                                else R.string.settings_crash_row,
                                crash.label,
                                crash.detail,
                            ),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    }
}
