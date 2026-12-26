package com.tntmux.core.workspace

import com.tntmux.core.model.ConfigBackup
import com.tntmux.core.model.ConfigImportMode
import com.tntmux.core.model.ConfigImportOutcome

/** Raised when configuration export or import runs before the workspace loads or during Exit. */
class ConfigTransferUnavailableException(
    message: String = "Configuration transfer is unavailable until the workspace is ready.",
) : IllegalStateException(message)

/** Coordinates live export and import of non-secret hosts, workspace layout, and preferences. */
interface WorkspaceConfigTransfer {
    /**
     * Snapshots and encodes the current hosts, workspace collection, and preferences as a
     * non-secret JSON backup.
     */
    suspend fun exportConfig(): ByteArray

    /**
     * Applies [backup] in [mode], retiring live connections on replace, persisting across hosts,
     * preferences, and workspace stores with rollback on partial failure, and reconnecting tiles.
     */
    suspend fun importConfig(
        backup: ConfigBackup,
        mode: ConfigImportMode,
    ): ConfigImportOutcome
}
