package com.tntmux

import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.tntmux.core.data.readBounded
import com.tntmux.core.model.ConfigBackup
import com.tntmux.core.model.ConfigBackupCodec
import com.tntmux.core.model.ConfigBackupError
import com.tntmux.core.model.ConfigBackupException
import com.tntmux.core.model.ConfigImportMode
import com.tntmux.core.model.MAX_CONFIG_BACKUP_BYTES
import com.tntmux.core.model.summary
import com.tntmux.core.workspace.ConfigTransferUnavailableException
import com.tntmux.core.workspace.WorkspaceConfigTransfer
import com.tntmux.feature.settings.ConfigTransferActions
import com.tntmux.feature.settings.ConfigTransferFailure
import com.tntmux.feature.settings.ConfigTransferStatus
import com.tntmux.feature.settings.ConfigTransferUiState
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** MIME types offered when picking a configuration backup through the system document picker. */
private val CONFIG_BACKUP_IMPORT_MIME_TYPES = arrayOf("application/json", "text/plain", "*/*")

/** Suggested filename for a new configuration export on [date]. */
internal fun configBackupFileName(date: LocalDate = LocalDate.now()): String =
    "tntmux-config-$date.json"

/**
 * Writes [bytes] to [uri] off the main thread, requesting truncation (`"wt"`) and falling back to
 * `"w"` for document providers that reject `"wt"`.
 */
internal suspend fun writeConfigBackup(
    resolver: ContentResolver,
    uri: Uri,
    bytes: ByteArray,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    withContext(ioDispatcher) {
        val stream =
            try {
                resolver.openOutputStream(uri, "wt")
            } catch (_: Exception) {
                null
            }
                ?: resolver.openOutputStream(uri, "w")
                ?: throw IOException("Could not open backup destination")
        stream.use { output ->
            output.write(bytes)
            output.flush()
        }
    }
}

/**
 * Reads and decodes a [ConfigBackup] from [uri] off the main thread, enforcing
 * [MAX_CONFIG_BACKUP_BYTES] before buffering the full file.
 */
internal suspend fun readConfigBackup(
    resolver: ContentResolver,
    uri: Uri,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): ConfigBackup =
    withContext(ioDispatcher) {
        val stream =
            resolver.openInputStream(uri) ?: throw IOException("Could not open backup source")
        val bytes = stream.use { input ->
            try {
                input.readBounded(MAX_CONFIG_BACKUP_BYTES, "Configuration backup is too large")
            } catch (error: IllegalArgumentException) {
                throw ConfigBackupException(
                    ConfigBackupError.TOO_LARGE,
                    "Configuration backup is too large",
                    error,
                )
            }
        }
        ConfigBackupCodec.decode(bytes)
    }

/**
 * App-scoped coordinator for SAF file I/O, import preview state, and [WorkspaceConfigTransfer]
 * calls. Owned by [AppGraph] on `mainScope` so active transfers and preview state outlive rotation
 * and Back navigation.
 */
class AppConfigTransferController(
    private val transfer: WorkspaceConfigTransfer,
    private val resolver: ContentResolver,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutableUiState = MutableStateFlow(ConfigTransferUiState())
    val uiState: StateFlow<ConfigTransferUiState> = mutableUiState
    private var pendingBackup: ConfigBackup? = null

    fun exportTo(uri: Uri) {
        if (mutableUiState.value.busy) return
        mutableUiState.value = mutableUiState.value.copy(busy = true, status = null)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var status: ConfigTransferStatus? = null
            try {
                val bytes = transfer.exportConfig()
                status =
                    try {
                        writeConfigBackup(resolver, uri, bytes, ioDispatcher)
                        ConfigTransferStatus.Exported
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ConfigTransferStatus.Failed(ConfigTransferFailure.WriteFailed)
                    }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ConfigTransferUnavailableException) {
                status = ConfigTransferStatus.Failed(ConfigTransferFailure.NotReady)
            } catch (error: ConfigBackupException) {
                status = ConfigTransferStatus.Failed(ConfigTransferFailure.Backup(error.reason))
            } catch (_: Exception) {
                status = ConfigTransferStatus.Failed(ConfigTransferFailure.ExportFailed)
            } finally {
                mutableUiState.value = mutableUiState.value.copy(busy = false, status = status)
            }
        }
    }

    fun loadImport(uri: Uri) {
        if (mutableUiState.value.busy) return
        pendingBackup = null
        mutableUiState.value =
            mutableUiState.value.copy(busy = true, pendingImport = null, status = null)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var loaded: ConfigBackup? = null
            var failure: ConfigTransferStatus? = null
            try {
                loaded = readConfigBackup(resolver, uri, ioDispatcher)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ConfigBackupException) {
                failure = ConfigTransferStatus.Failed(ConfigTransferFailure.Backup(error.reason))
            } catch (_: Exception) {
                failure = ConfigTransferStatus.Failed(ConfigTransferFailure.ReadFailed)
            } finally {
                pendingBackup = loaded
                mutableUiState.value =
                    if (loaded != null) {
                        mutableUiState.value.copy(
                            busy = false,
                            pendingImport = loaded.summary(),
                            importMode = ConfigImportMode.MERGE,
                            status = null,
                        )
                    } else {
                        mutableUiState.value.copy(
                            busy = false,
                            pendingImport = null,
                            status = failure,
                        )
                    }
            }
        }
    }

    fun selectMode(mode: ConfigImportMode) {
        if (mutableUiState.value.busy || pendingBackup == null) return
        mutableUiState.value = mutableUiState.value.copy(importMode = mode)
    }

    fun dismissImport() {
        if (mutableUiState.value.busy) return
        pendingBackup = null
        mutableUiState.value = mutableUiState.value.copy(pendingImport = null)
    }

    fun confirmImport() {
        val backup = pendingBackup ?: return
        if (mutableUiState.value.busy) return
        val mode = mutableUiState.value.importMode
        mutableUiState.value = mutableUiState.value.copy(busy = true, status = null)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var status: ConfigTransferStatus? = null
            try {
                status = ConfigTransferStatus.Imported(transfer.importConfig(backup, mode))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ConfigTransferUnavailableException) {
                status = ConfigTransferStatus.Failed(ConfigTransferFailure.NotReady)
            } catch (error: ConfigBackupException) {
                status = ConfigTransferStatus.Failed(ConfigTransferFailure.Backup(error.reason))
            } catch (_: Exception) {
                status = ConfigTransferStatus.Failed(ConfigTransferFailure.ImportFailed)
            } finally {
                pendingBackup = null
                mutableUiState.value =
                    mutableUiState.value.copy(busy = false, pendingImport = null, status = status)
            }
        }
    }
}

/** Wires SAF document pickers to the app-scoped [controller] for the Settings route. */
@Composable
internal fun rememberAppConfigTransfer(
    controller: AppConfigTransferController,
): Pair<ConfigTransferUiState, ConfigTransferActions> {
    val uiState by controller.uiState.collectAsState()
    val createDocument =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json"),
        ) { uri ->
            if (uri != null) controller.exportTo(uri)
        }
    val openDocument =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) controller.loadImport(uri)
        }
    val actions =
        remember(controller, createDocument, openDocument) {
            ConfigTransferActions(
                onExport = { createDocument.launch(configBackupFileName()) },
                onImport = { openDocument.launch(CONFIG_BACKUP_IMPORT_MIME_TYPES) },
                onSelectImportMode = controller::selectMode,
                onConfirmImport = controller::confirmImport,
                onDismissImport = controller::dismissImport,
            )
        }
    return uiState to actions
}
