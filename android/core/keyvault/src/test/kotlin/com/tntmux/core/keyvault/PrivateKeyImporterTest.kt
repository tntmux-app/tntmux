package com.tntmux.core.keyvault

import com.tntmux.core.connections.TokenSecurityException
import com.tntmux.ffi.ImportedKey
import com.tntmux.ffi.KeyImportException
import java.security.KeyStoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateKeyImporterTest {
    @Test
    fun mapsParserAndStorageFailuresToImportOutcomes() = runBlocking {
        val keys = FakeImportedKeys()
        var failure: Exception? = null
        val importer =
            FfiPrivateKeyImporter(keys) { _, _ ->
                failure?.let { throw it }
                edImported("ssh-ed25519 AAAAed")
            }
        val cases =
            listOf(
                KeyImportException.PassphraseNeeded() to KeyImportResult.PassphraseRequired,
                KeyImportException.WrongPassphrase() to KeyImportResult.PassphraseRequired,
                KeyImportException.NotAKey() to KeyImportResult.Unreadable,
                KeyImportException.UnsupportedEncryption() to KeyImportResult.UnsupportedEncryption,
                KeyImportException.Dsa() to KeyImportResult.Dsa,
                KeyImportException.SecurityKey() to KeyImportResult.SecurityKey,
                KeyImportException.RsaSize(1024u) to KeyImportResult.RsaSize(1024u),
                KeyImportException.Unsupported("Ed448") to KeyImportResult.Unsupported("Ed448"),
                KeyImportException.Unsupported("ssh-\u202eevil") to
                    KeyImportResult.Unsupported("ssh-\u202eevil"),
                KeyImportException.Unsupported("x".repeat(65)) to
                    KeyImportResult.Unsupported("x".repeat(65)),
                IllegalStateException("parser fault") to KeyImportResult.Unreadable,
                CancellationException("cancelled parse") to KeyImportResult.Unreadable,
            )
        for ((error, result) in cases) {
            failure = error
            assertEquals(result, importer.importKey("key", null, null))
        }
        failure = null
        keys.outcome = KeyImportResult.RsaRequiresHardware
        assertEquals(KeyImportResult.RsaRequiresHardware, importer.importKey("key", null, null))
        keys.outcome = KeyImportResult.KeyPreparationFailed
        assertEquals(KeyImportResult.KeyPreparationFailed, importer.importKey("key", null, null))
        keys.outcome = null
        keys.failure = TokenSecurityException("busy", KeyStoreException("busy"))
        assertEquals(KeyImportResult.StorageUnavailable, importer.importKey("key", null, null))

        val cancelledKey = edImported("ssh-ed25519 AAAAed")
        val cancelledStoreImporter = FfiPrivateKeyImporter(keys) { _, _ -> cancelledKey }
        keys.failure = CancellationException("store cancelled independently")
        assertEquals(
            KeyImportResult.StorageUnavailable,
            cancelledStoreImporter.importKey("key", null, null),
        )
        assertTrue(cancelledKey.privateKey.all { it == 0.toByte() })
        assertTrue(keys.labels.isEmpty())
    }

    @Test
    fun namesImportedKeysAndWipesTheirPrivateMaterial() = runBlocking {
        val keys = FakeImportedKeys()
        val parsed = mutableListOf<Pair<String, String?>>()
        var key = edImported("ssh-ed25519 AAAAed laptop key")
        val importer =
            FfiPrivateKeyImporter(keys) { text, passphrase ->
                parsed += text to passphrase
                key
            }
        assertEquals(
            KeyImportResult.Imported("key-1"),
            importer.importKey("encrypted", "right", "id_ed25519"),
        )
        assertEquals(listOf("encrypted" to "right"), parsed)
        assertTrue(key.privateKey.all { it == 0.toByte() })

        key = edImported("ssh-ed25519 AAAAed")
        assertEquals(KeyImportResult.Imported("key-2"), importer.importKey("key", null, "work.pem"))
        key = edImported("ssh-ed25519 AAAAed")
        assertEquals(KeyImportResult.Imported("key-3"), importer.importKey("key", null, null))
        key = edImported("ssh-ed25519 AAAAed   ")
        assertEquals(
            KeyImportResult.Imported("key-4"),
            importer.importKey("key", null, "blank.pem"),
        )
        assertEquals(listOf("laptop key", "work.pem", "", "blank.pem"), keys.labels)
        assertTrue(keys.imported.all { it.privateKey.all { value -> value == 0.toByte() } })
    }

    @Test
    fun cancellationBeforeOrDuringStorageWipesTheKeyAndLeavesNothingImported() = runBlocking {
        withTimeout(3_000) {
            val keys = FakeImportedKeys()
            val beforeStorage = edImported("ssh-ed25519 AAAAed")
            launch {
                val task = coroutineContext[Job]!!
                val importer =
                    FfiPrivateKeyImporter(keys) { _, _ ->
                        task.cancel()
                        beforeStorage
                    }
                importer.importKey("key", null, null)
            }
                .join()
            assertTrue(keys.labels.isEmpty())
            assertTrue(beforeStorage.privateKey.all { it == 0.toByte() })

            val duringStorage = edImported("ssh-ed25519 AAAAed")
            keys.gate = CompletableDeferred()
            val importer = FfiPrivateKeyImporter(keys) { _, _ -> duringStorage }
            launch(start = CoroutineStart.UNDISPATCHED) { importer.importKey("key", null, null) }
                .cancelAndJoin()
            assertTrue(keys.labels.isEmpty())
            assertTrue(duringStorage.privateKey.all { it == 0.toByte() })
        }
    }
}

private class FakeImportedKeys : ImportedKeys {
    override val importedKeys = MutableStateFlow<List<ImportedSshKey>>(emptyList())
    val imported = mutableListOf<ImportedKey>()
    val labels = mutableListOf<String>()
    var failure: Exception? = null
    var outcome: KeyImportResult.StorageOutcome? = null
    var gate: CompletableDeferred<Unit>? = null

    override suspend fun importKey(
        key: ImportedKey,
        label: String,
    ): KeyImportResult.StorageOutcome {
        gate?.await()
        failure?.let { throw it }
        outcome?.let {
            return it
        }
        imported += key
        labels += label
        return KeyImportResult.Imported("key-${labels.size}")
    }

    override suspend fun delete(keyId: String) {
        error("Unexpected deletion of $keyId")
    }
}
