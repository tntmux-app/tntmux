package com.tntmux.feature.settings

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.tntmux.core.model.ConfigBackupError
import com.tntmux.core.model.ConfigBackupSummary
import com.tntmux.core.model.ConfigImportMode
import com.tntmux.core.model.ConfigImportOutcome
import com.tntmux.core.testing.WorkspaceComposeHostTest
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class ConfigTransferSettingsTest : WorkspaceComposeHostTest() {
    @Test
    fun backupSectionDisablesWhileNotEditableAndTriggersExportAndImportCallbacks() {
        val f = workspaceFixture(desktopCollection().copy(autoResume = false))
        val loadGate = CompletableDeferred<Unit>()
        val transferState = mutableStateOf(ConfigTransferUiState())
        var exports = 0
        var imports = 0
        val actions =
            ConfigTransferActions(
                onExport = { exports++ },
                onImport = { imports++ },
                onSelectImportMode = {},
                onConfirmImport = {},
                onDismissImport = {},
            )
        try {
            onMain {
                f.repo.loadGate = loadGate
                f.owner.foregroundEntry(deliberate = false)
            }
            content {
                MaterialTheme {
                    WorkspaceSettingsScreen(
                        settings = f.owner.settings,
                        onEditKeys = {},
                        onEditShortcuts = {},
                        onSupport = {},
                        onAbout = {},
                        onSshKeys = {},
                        configTransfer = transferState.value,
                        configTransferActions = actions,
                    )
                }
            }
            compose.onNodeWithText("Export configuration").performScrollTo().assertIsNotEnabled()
            compose.onNodeWithText("Import configuration").performScrollTo().assertIsNotEnabled()

            compose.runOnIdle { loadGate.complete(Unit) }
            compose.waitUntil(2_000) { f.owner.settings.state.value.editable }

            compose
                .onNodeWithText("Export configuration")
                .performScrollTo()
                .assertIsEnabled()
                .performClick()
            compose
                .onNodeWithText("Import configuration")
                .performScrollTo()
                .assertIsEnabled()
                .performClick()
            compose.runOnIdle {
                assertEquals(1, exports)
                assertEquals(1, imports)
                transferState.value = ConfigTransferUiState(busy = true)
            }
            compose.onNodeWithText("Export configuration").performScrollTo().assertIsNotEnabled()
            compose.onNodeWithText("Import configuration").performScrollTo().assertIsNotEnabled()

            compose.runOnIdle {
                transferState.value = ConfigTransferUiState(status = ConfigTransferStatus.Exported)
            }
            compose
                .onNodeWithText(
                    "Configuration exported. Passwords, SSH keys, Tailscale token, and host-key pins are not included.",
                )
                .performScrollTo()
                .assertIsDisplayed()

            compose.runOnIdle {
                transferState.value =
                    ConfigTransferUiState(
                        status =
                            ConfigTransferStatus.Failed(
                                ConfigTransferFailure.Backup(ConfigBackupError.INVALID_HOSTS),
                            ),
                    )
            }
            compose
                .onNodeWithText("This backup's host list is invalid.")
                .performScrollTo()
                .assertIsDisplayed()
        } finally {
            compose.runOnIdle {
                loadGate.complete(Unit)
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun importPreviewDialogShowsCountsNoticesModeToggleAndBusyProtection() {
        val f = workspaceFixture(desktopCollection().copy(autoResume = false))
        val richSummary =
            ConfigBackupSummary(
                hostCount = 3,
                tileCount = 2,
                sessionColorCount = 2,
                macroCount = 1,
                shortcutCount = 2,
                hasCustomExtraKeys = true,
                passwordHostCount = 2,
                sshKeyHostCount = 1,
            )
        val transferState =
            mutableStateOf(
                ConfigTransferUiState(
                    pendingImport = richSummary,
                    importMode = ConfigImportMode.MERGE,
                ),
            )
        val selectedModes = mutableListOf<ConfigImportMode>()
        var confirmed = 0
        var dismissed = 0
        val actions =
            ConfigTransferActions(
                onExport = {},
                onImport = {},
                onSelectImportMode = { mode ->
                    selectedModes += mode
                    transferState.value = transferState.value.copy(importMode = mode)
                },
                onConfirmImport = { confirmed++ },
                onDismissImport = { dismissed++ },
            )
        try {
            onMain { f.owner.foregroundEntry(deliberate = false) }
            content {
                MaterialTheme {
                    WorkspaceSettingsScreen(
                        settings = f.owner.settings,
                        onEditKeys = {},
                        onEditShortcuts = {},
                        onSupport = {},
                        onAbout = {},
                        onSshKeys = {},
                        configTransfer = transferState.value,
                        configTransferActions = actions,
                    )
                }
            }
            compose.onNodeWithText("Backup contains 3 hosts and 2 open tiles.").assertIsDisplayed()
            compose
                .onNodeWithText(
                    "Also includes: 2 session colors, 1 macro, 2 shortcuts, custom extra keys.",
                )
                .assertIsDisplayed()
            compose
                .onNodeWithText(
                    "Passwords, SSH keys, Tailscale token, and host-key pins are excluded from backups and must be re-entered on a new device.",
                )
                .assertIsDisplayed()
            compose
                .onNodeWithText("2 hosts use passwords. Re-enter their passwords on a new device.")
                .assertIsDisplayed()
            compose
                .onNodeWithText("1 host uses an SSH key. Import its key on a new device.")
                .assertIsDisplayed()

            compose.onNodeWithText("Merge with existing").assertIsSelected()
            compose.onNodeWithText("Replace existing").performClick()
            compose.onNodeWithText("Replace existing").assertIsSelected()
            compose.onNodeWithText("Merge with existing").performClick()
            compose.onNodeWithText("Import").performClick()
            compose.onNodeWithText("Cancel").performClick()
            compose.runOnIdle {
                assertEquals(
                    listOf(ConfigImportMode.REPLACE, ConfigImportMode.MERGE),
                    selectedModes,
                )
                assertEquals(1, confirmed)
                assertEquals(1, dismissed)
                dialogHost!!.requestDismiss()
                assertEquals(2, dismissed)
            }

            // While busy, dismiss requests and buttons stay locked.
            compose.runOnIdle { transferState.value = transferState.value.copy(busy = true) }
            compose.onNodeWithText("Importing…").assertIsNotEnabled()
            compose.onNodeWithText("Cancel").assertIsNotEnabled()
            compose.runOnIdle {
                dialogHost!!.requestDismiss()
                assertEquals(2, dismissed)
            }

            // Minimal summary omits extras and password/SSH-key specific notices.
            compose.runOnIdle {
                transferState.value =
                    ConfigTransferUiState(
                        pendingImport =
                            ConfigBackupSummary(
                                hostCount = 1,
                                tileCount = 1,
                                sessionColorCount = 0,
                                macroCount = 0,
                                shortcutCount = 0,
                                hasCustomExtraKeys = false,
                                passwordHostCount = 0,
                                sshKeyHostCount = 0,
                            ),
                    )
            }
            compose.onNodeWithText("Backup contains 1 host and 1 open tile.").assertIsDisplayed()
            compose.onNodeWithText("Also includes:", substring = true).assertDoesNotExist()
            compose.onNodeWithText("password.", substring = true).assertDoesNotExist()
            compose.onNodeWithText("SSH key.", substring = true).assertDoesNotExist()
        } finally {
            compose.runOnIdle {
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun formatsEveryTransferStatusOutcomeAndFailureReason() {
        val res = activity.get().resources
        assertNull(
            res.configBackupExtras(ConfigBackupSummary(1, 0, 0, 0, 0, false, 0, 0)),
        )
        assertEquals(
            "Configuration exported. Passwords, SSH keys, Tailscale token, and host-key pins are not included.",
            res.configTransferStatusText(ConfigTransferStatus.Exported),
        )
        assertEquals(
            "Configuration replaced: 2 hosts and 1 open tile.",
            res.configTransferStatusText(
                ConfigTransferStatus.Imported(
                    ConfigImportOutcome(ConfigImportMode.REPLACE, 2, 0, 1, 0),
                ),
            ),
        )
        assertEquals(
            "Configuration merged: added 1 host and 2 open tiles.",
            res.configTransferStatusText(
                ConfigTransferStatus.Imported(
                    ConfigImportOutcome(ConfigImportMode.MERGE, 1, 0, 2, 0),
                ),
            ),
        )
        assertEquals(
            "Configuration merged: added 1 host and 0 open tiles (2 hosts and 1 open tile kept).",
            res.configTransferStatusText(
                ConfigTransferStatus.Imported(
                    ConfigImportOutcome(ConfigImportMode.MERGE, 1, 2, 0, 1),
                ),
            ),
        )
        assertEquals(
            "Configuration merged: added 0 hosts and 1 open tile (0 hosts and 1 open tile kept).",
            res.configTransferStatusText(
                ConfigTransferStatus.Imported(
                    ConfigImportOutcome(ConfigImportMode.MERGE, 0, 0, 1, 1),
                ),
            ),
        )

        val expectedBackupErrors =
            mapOf(
                ConfigBackupError.TOO_LARGE to
                    "This file is too large to be a TNTmux configuration backup.",
                ConfigBackupError.INVALID_UTF8 to "This file is not valid UTF-8 text.",
                ConfigBackupError.MALFORMED_JSON to "This file is not valid JSON.",
                ConfigBackupError.UNSUPPORTED_FORMAT to
                    "This file is not a TNTmux configuration backup.",
                ConfigBackupError.UNSUPPORTED_SCHEMA to
                    "This backup uses a newer or unsupported schema version.",
                ConfigBackupError.INVALID_HOSTS to "This backup's host list is invalid.",
                ConfigBackupError.INVALID_WORKSPACE to "This backup's workspace layout is invalid.",
                ConfigBackupError.INVALID_PREFERENCES to "This backup's preferences are invalid.",
            )
        for ((error, expected) in expectedBackupErrors) {
            assertEquals(
                expected,
                res.configTransferStatusText(
                    ConfigTransferStatus.Failed(ConfigTransferFailure.Backup(error)),
                ),
            )
        }
        assertEquals(
            "Could not read the selected file.",
            res.configTransferStatusText(
                ConfigTransferStatus.Failed(ConfigTransferFailure.ReadFailed),
            ),
        )
        assertEquals(
            "Could not write the backup file.",
            res.configTransferStatusText(
                ConfigTransferStatus.Failed(ConfigTransferFailure.WriteFailed),
            ),
        )
        assertEquals(
            "Configuration could not be exported. Retry.",
            res.configTransferStatusText(
                ConfigTransferStatus.Failed(ConfigTransferFailure.ExportFailed),
            ),
        )
        assertEquals(
            "Configuration could not be imported. Retry.",
            res.configTransferStatusText(
                ConfigTransferStatus.Failed(ConfigTransferFailure.ImportFailed),
            ),
        )
        assertEquals(
            "Configuration transfer is unavailable until the workspace loads.",
            res.configTransferStatusText(
                ConfigTransferStatus.Failed(ConfigTransferFailure.NotReady),
            ),
        )
    }
}
