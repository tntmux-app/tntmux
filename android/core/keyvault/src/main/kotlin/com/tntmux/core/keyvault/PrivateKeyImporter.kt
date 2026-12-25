package com.tntmux.core.keyvault

/**
 * Imports a private key. Callers run the import on an I/O dispatcher. Implementations propagate
 * cancellation of the calling import and report other outcomes as [KeyImportResult].
 */
fun interface PrivateKeyImporter {
    suspend fun importKey(text: String, passphrase: String?, fileName: String?): KeyImportResult
}

sealed interface KeyImportResult {
    /** The outcomes of offering a parsed key to the vault. */
    sealed interface StorageOutcome : KeyImportResult

    data class Imported(val id: String) : StorageOutcome

    data object PassphraseRequired : KeyImportResult

    sealed interface Failure : KeyImportResult

    data object Unreadable : Failure

    data object UnsupportedEncryption : Failure

    data object Dsa : Failure

    data object SecurityKey : Failure

    data class RsaSize(val bits: UInt) : Failure

    data class Unsupported(val algorithm: String) : Failure

    data object RsaRequiresHardware : Failure, StorageOutcome

    /** Android could not prepare the private key or its certificate for secure storage. */
    data object KeyPreparationFailed : Failure, StorageOutcome

    data object StorageUnavailable : Failure
}
