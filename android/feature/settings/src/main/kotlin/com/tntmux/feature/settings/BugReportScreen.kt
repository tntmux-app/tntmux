package com.tntmux.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.R as UiR

/** Upload state for one crash report on [BugReportScreen]. */
enum class CrashSendStatus {
    IDLE,
    SENDING,
    SENT,
}

/**
 * Preview and export screen for bug reports and crash reports opened from Settings › Support. Shows
 * the exact text that Copy or Share exports, with an off-by-default switch behind an explicit
 * consent dialog for optional setup details. When viewing a crash report in a build with a Sentry
 * DSN configured, also offers an explicit button to upload only the Tier 1 crash data.
 */
@Composable
fun BugReportScreen(
    reportText: String?,
    includeSetupDetails: Boolean,
    onIncludeSetupDetailsChange: (Boolean) -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    sharing: Boolean,
    crashSendStatus: CrashSendStatus = CrashSendStatus.IDLE,
    crashSendError: String? = null,
    onSendCrashReport: (() -> Unit)? = null,
) {
    var confirmingSetupDetails by remember { mutableStateOf(false) }
    val includeTitle = stringResource(R.string.settings_include_setup_details)
    val lines = remember(reportText) { reportText?.lines().orEmpty() }
    val ready = reportText != null

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            stringResource(
                if (onSendCrashReport != null) R.string.settings_crash_send_privacy_note
                else R.string.settings_bug_report_privacy_note,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        SettingSwitch(
            title = includeTitle,
            summary = stringResource(R.string.settings_include_setup_details_summary),
            checked = includeSetupDetails,
            enabled = ready && !sharing,
            onChange = { checked ->
                if (checked) {
                    confirmingSetupDetails = true
                } else {
                    onIncludeSetupDetailsChange(false)
                }
            },
        )
        Surface(
            modifier = Modifier.fillMaxWidth().weight(1f),
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
        ) {
            if (!ready) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator()
                        Text(
                            stringResource(R.string.settings_bug_report_loading),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().testTag("Bug report preview"),
                    contentPadding = PaddingValues(12.dp),
                ) {
                    itemsIndexed(lines) { _, line ->
                        Text(
                            text = line,
                            style =
                                MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                ),
                        )
                    }
                }
            }
        }
        if (onSendCrashReport != null) {
            val statusModifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            if (crashSendStatus == CrashSendStatus.SENT) {
                Text(
                    stringResource(R.string.settings_crash_report_sent_status),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = statusModifier,
                )
            } else if (crashSendError != null) {
                Text(
                    crashSendError,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = statusModifier,
                )
            }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(onClick = onCopy, enabled = ready) {
                Text(stringResource(UiR.string.copy))
            }
            if (onSendCrashReport != null) {
                OutlinedButton(onClick = onShare, enabled = ready && !sharing) {
                    Text(stringResource(R.string.settings_share))
                }
                Button(
                    onClick = onSendCrashReport,
                    enabled = ready && crashSendStatus == CrashSendStatus.IDLE,
                ) {
                    Text(
                        stringResource(
                            when (crashSendStatus) {
                                CrashSendStatus.IDLE -> R.string.settings_send_crash_report
                                CrashSendStatus.SENDING -> R.string.settings_sending_crash_report
                                CrashSendStatus.SENT -> R.string.settings_crash_report_sent
                            },
                        ),
                    )
                }
            } else {
                Button(onClick = onShare, enabled = ready && !sharing) {
                    Text(stringResource(R.string.settings_share))
                }
            }
        }
    }

    if (confirmingSetupDetails && !includeSetupDetails) {
        AppDialog(
            onDismissRequest = { confirmingSetupDetails = false },
            title = { Text(stringResource(R.string.settings_include_setup_details_dialog_title)) },
            text = {
                Text(
                    stringResource(R.string.settings_include_setup_details_dialog_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmingSetupDetails = false
                        onIncludeSetupDetailsChange(true)
                    },
                ) {
                    Text(stringResource(R.string.settings_include_setup_details_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingSetupDetails = false }) {
                    Text(stringResource(UiR.string.cancel))
                }
            },
        )
    }
}
