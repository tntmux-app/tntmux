package com.tntmux.core.keyvault

import com.tntmux.ffi.ImportedKey
import com.tntmux.ffi.ImportedKeyMaterial
import com.tntmux.ffi.KeyImportException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow

/** A stand-in for parsing and storing a key through the production importer. */
class RecordingKeyImport : SshKeyCatalog {
    override val importedKeys = MutableStateFlow<List<ImportedSshKey>>(emptyList())
    val releaseStorage = CompletableDeferred<Unit>()
    val storedLabels = mutableListOf<String>()
    var storageAttempts = 0
        private set

    var parse: (String, String?) -> TestParsedKey = { _, _ -> error("Unexpected parse") }

    private val store =
        object : ImportedKeys, SshKeyCatalog by this {
            override suspend fun importKey(
                key: ImportedKey,
                label: String,
            ): KeyImportResult.StorageOutcome {
                storageAttempts++
                releaseStorage.await()
                storedLabels += label
                return KeyImportResult.Imported("key-${storedLabels.size}")
            }
        }

    val importer: PrivateKeyImporter =
        FfiPrivateKeyImporter(store) { text, passphrase ->
            parse(text, passphrase).record
        }

    fun requirePassphrase(): Nothing = throw KeyImportException.PassphraseNeeded()

    fun rejectPassphrase(): Nothing = throw KeyImportException.WrongPassphrase()

    override suspend fun delete(keyId: String): Nothing = error("Unexpected deletion of $keyId")
}

/** The bytes the importer owns and wipes after reading a stand-in key. */
class TestParsedKey {
    val privateKey: ByteArray = byteArrayOf(7, 7)
    val seed: ByteArray = byteArrayOf(8)

    internal val record =
        ImportedKey(
            "ssh-ed25519",
            256u,
            "ssh-ed25519 AAAAed",
            "SHA256:test",
            privateKey,
            ImportedKeyMaterial.Ed25519(seed),
        )
}
