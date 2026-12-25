package com.tntmux.diagnostics

import java.io.File
import java.io.FileOutputStream
import kotlinx.serialization.json.Json

internal val energyJson = Json {
    encodeDefaults = false
    explicitNulls = false
    ignoreUnknownKeys = true
}

/**
 * `files/diagnostics/energy.json`, written only by the recorder at foreground/background changes,
 * Exit, and reset. Excluded from backups.
 */
class EnergyStore(private val file: File) {
    /** The saved record, or null when missing or unreadable (kept aside as `.corrupt`). */
    fun load(): EnergyLedger? {
        if (!file.exists()) return null
        val decoded = runCatching {
            energyJson.decodeFromString(EnergyLedger.serializer(), file.readText())
        }
            .getOrNull()
        val ledger = decoded?.sanitized()
        if (ledger == null)
            runCatching { file.copyTo(File(file.path + ".corrupt"), overwrite = true) }
        return ledger
    }

    /** Atomically replaces the file; false when the write failed. */
    fun save(ledger: EnergyLedger): Boolean = runCatching {
        file.parentFile?.mkdirs()
        val temp = File(file.path + ".tmp")
        FileOutputStream(temp).use { out ->
            out.write(energyJson.encodeToString(EnergyLedger.serializer(), ledger).toByteArray())
            out.fd.sync()
        }
        check(temp.renameTo(file)) { "rename failed" }
    }
        .isSuccess
}
