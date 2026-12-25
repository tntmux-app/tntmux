package com.tntmux.feature.keys

import androidx.lifecycle.ViewModelStore
import com.tntmux.core.keyvault.ImportedSshKey
import com.tntmux.core.keyvault.KeyImportResult
import com.tntmux.core.keyvault.KeyStorage
import com.tntmux.core.keyvault.PrivateKeyImporter
import com.tntmux.core.keyvault.SshKeyCatalog
import com.tntmux.core.keyvault.StoredSshKey
import com.tntmux.core.secrets.EncryptedToken
import com.tntmux.core.ui.UiMessage
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SshKeysViewModelTest {
    @Test
    fun anEncryptedKeysImportAsksForItsPassphraseUntilItOpensAndListsKeysByName(): Unit =
        runBlocking {
            val keys = FakeImportedKeys()
            val parsed = mutableListOf<Pair<String, String?>>()
            val scope = CoroutineScope(Dispatchers.Unconfined)
            val vm =
                SshKeysViewModel(
                    keys,
                    PrivateKeyImporter { text, passphrase, fileName ->
                        parsed += text to passphrase
                        assertEquals("id_ed25519", fileName)
                        if (passphrase == "right") KeyImportResult.Imported("key-1")
                        else KeyImportResult.PassphraseRequired
                    },
                    dispatcher = Dispatchers.Unconfined,
                    scope = scope,
                )
            val file = "encrypted".encodeToByteArray()
            vm.importFile("editor") { KeyFile(file, "id_ed25519") }
            assertEquals(KeyImportUi.Passphrase(wrong = false, "editor"), vm.state.value.import)
            assertArrayEquals("the file's bytes, once read", ByteArray(9), file)
            // A pending passphrase prevents a second import.
            vm.importFile("other") { error("read while another import waits") }
            vm.submitPassphrase("wrong")
            assertEquals(KeyImportUi.Passphrase(wrong = true, "editor"), vm.state.value.import)
            vm.submitPassphrase("right")
            assertEquals(KeyImportUi.Imported("key-1", "editor"), vm.state.value.import)
            assertEquals(
                listOf("encrypted" to null, "encrypted" to "wrong", "encrypted" to "right"),
                parsed,
            )
            // Once shown, the import is done: a passphrase with nothing waiting is ignored.
            vm.importShown()
            assertEquals(KeyImportUi.Idle, vm.state.value.import)
            vm.submitPassphrase("right")
            assertEquals(3, parsed.size)
            vm.importShown()
            assertEquals(KeyImportUi.Idle, vm.state.value.import)

            // Keys list in name order, case aside, an unnamed one by its type.
            fun stored(label: String?, type: String, storage: KeyStorage, fingerprint: String) =
                StoredSshKey(
                    "line $fingerprint",
                    fingerprint,
                    storage,
                    if (storage == KeyStorage.ENCRYPTED) EncryptedToken("alias", "iv", "ct")
                    else null,
                    label,
                    type,
                )
            keys.importedKeys.value =
                listOf(
                    ImportedSshKey(
                        "key-b",
                        stored("zeta", "RSA 3072", KeyStorage.KEYSTORE, "SHA256:b"),
                    ),
                    ImportedSshKey(
                        "key-a",
                        stored(null, "Ed25519", KeyStorage.ENCRYPTED, "SHA256:a"),
                    ),
                    ImportedSshKey(
                        "key-c",
                        stored("Alpha", "ECDSA P-256", KeyStorage.KEYSTORE, "SHA256:c"),
                    ),
                )
            assertEquals(
                listOf(
                    KeyRow(
                        "key-c",
                        "Alpha",
                        "ECDSA P-256",
                        "SHA256:c",
                        KeyStorage.KEYSTORE,
                        "line SHA256:c",
                    ),
                    KeyRow(
                        "key-a",
                        "Ed25519",
                        "Ed25519",
                        "SHA256:a",
                        KeyStorage.ENCRYPTED,
                        "line SHA256:a",
                    ),
                    KeyRow(
                        "key-b",
                        "zeta",
                        "RSA 3072",
                        "SHA256:b",
                        KeyStorage.KEYSTORE,
                        "line SHA256:b",
                    ),
                ),
                vm.state.value.keys,
            )
            scope.cancel()
        }

    @Test
    fun anImportSaysInOneLineWhyAKeyIsntImportedAndOnlyItsOwnScreenEndsIt(): Unit = runBlocking {
        val keys = FakeImportedKeys()
        var result: KeyImportResult = KeyImportResult.Unreadable
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val vm =
            SshKeysViewModel(
                keys,
                PrivateKeyImporter { _, _, _ ->
                    keys.gate?.await()
                    result
                },
                scope,
                Dispatchers.Unconfined,
            )
        fun failure(read: () -> KeyFile): KeyImportUi {
            vm.importFile("editor", read)
            return vm.state.value.import.also { vm.importShown() }
        }
        val file: () -> KeyFile = { KeyFile("key".encodeToByteArray(), null) }
        val refusals =
            listOf(
                KeyImportResult.Unreadable to UiMessage.Resource(R.string.keys_not_private_key),
                KeyImportResult.UnsupportedEncryption to
                    UiMessage.Resource(R.string.keys_unsupported_encryption),
                KeyImportResult.Dsa to UiMessage.Resource(R.string.keys_dsa),
                KeyImportResult.SecurityKey to UiMessage.Resource(R.string.keys_security_key),
                KeyImportResult.RsaSize(1024u) to
                    UiMessage.Resource(R.string.keys_rsa_size, "1024"),
                KeyImportResult.Unsupported("Ed448") to
                    UiMessage.Resource(R.string.keys_named_key_type, "Ed448"),
                // A name from the file that wouldn't show safely isn't shown.
                KeyImportResult.Unsupported("ssh-\u202eevil") to
                    UiMessage.Resource(R.string.keys_unsupported_type),
                KeyImportResult.Unsupported("x".repeat(65)) to
                    UiMessage.Resource(R.string.keys_unsupported_type),
            )
        for ((refusal, line) in refusals) {
            result = refusal
            assertEquals(KeyImportUi.Failed(line, "editor"), failure(file))
        }
        assertEquals(
            KeyImportUi.Failed(UiMessage.Resource(R.string.keys_file_too_large), "editor"),
            failure { throw KeyFileTooLarge() },
        )
        assertEquals(
            KeyImportUi.Failed(UiMessage.Resource(R.string.keys_file_unreadable), "editor"),
            failure { throw FileNotFoundException("gone") },
        )
        assertEquals(
            KeyImportUi.Failed(UiMessage.Resource(R.string.keys_file_unreadable), "editor"),
            failure { throw IllegalArgumentException("unknown URI") },
        )
        result = KeyImportResult.RsaRequiresHardware
        assertEquals(
            KeyImportUi.Failed(
                UiMessage.Resource(R.string.keys_rsa_requires_hardware),
                "editor",
            ),
            failure(file),
        )
        result = KeyImportResult.KeyPreparationFailed
        assertEquals(
            KeyImportUi.Failed(UiMessage.Resource(R.string.keys_key_preparation), "editor"),
            failure(file),
        )
        result = KeyImportResult.StorageUnavailable
        assertEquals(
            KeyImportUi.Failed(UiMessage.Resource(R.string.keys_import_busy), "editor"),
            failure(file),
        )
        // A finished import ends when its screen says so, or when another screen finds it.
        result = KeyImportResult.Imported("key-1")
        vm.importFile("editor", file)
        vm.cancelImport("editor")
        assertEquals(KeyImportUi.Idle, vm.state.value.import)

        // Only the screen that started an import ends it, and only while it has one; a passphrase
        // it waited for is
        // then forgotten.
        vm.cancelImport("editor")
        assertEquals(KeyImportUi.Idle, vm.state.value.import)
        result = KeyImportResult.PassphraseRequired
        vm.importFile("editor", file)
        vm.cancelImport("other")
        assertEquals(KeyImportUi.Passphrase(wrong = false, "editor"), vm.state.value.import)
        vm.cancelImport("editor")
        assertEquals(KeyImportUi.Idle, vm.state.value.import)
        vm.submitPassphrase("words")
        assertEquals(KeyImportUi.Idle, vm.state.value.import)
        // Canceling an in-flight import returns the screen to idle.
        val gate = CompletableDeferred<Unit>()
        keys.gate = gate
        result = KeyImportResult.Imported("key-2")
        vm.importFile("editor", file)
        assertEquals(KeyImportUi.Working("editor"), vm.state.value.import)
        vm.cancelImport("editor")
        gate.complete(Unit)
        assertEquals(KeyImportUi.Idle, vm.state.value.import)
        scope.cancel()
    }

    @Test
    fun anImportedKeyIsDeletedAndADeleteThatFailsSaysSoUntilTheNext(): Unit = runTest {
        val keys = FakeImportedKeys()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vm =
            SshKeysViewModel(
                keys,
                PrivateKeyImporter { _, _, _ -> error("no imports here") },
                backgroundScope,
                dispatcher,
            )
        val stored =
            StoredSshKey(
                "ssh-ed25519 AAAAed laptop",
                "SHA256:l",
                KeyStorage.ENCRYPTED,
                EncryptedToken("alias", "iv", "ct"),
                "laptop",
                "Ed25519",
            )
        keys.importedKeys.value =
            listOf(
                ImportedSshKey("key-l", stored),
                ImportedSshKey("key-m", stored.copy(label = "mobile")),
            )
        testScheduler.runCurrent()
        vm.deleteKey("key-l")
        testScheduler.runCurrent()
        assertEquals(listOf("key-l"), keys.deleted)
        assertEquals(listOf("key-m"), vm.state.value.keys.map { it.id })
        assertEquals(null, vm.state.value.deleteError)
        // One that fails says so in one line, and the next delete clears it.
        keys.failure = IOException("disk")
        vm.deleteKey("key-m")
        testScheduler.runCurrent()
        assertEquals(R.string.keys_delete_busy, vm.state.value.deleteError)
        assertEquals(listOf("key-m"), vm.state.value.keys.map { it.id })
        keys.failure = null
        vm.deleteKey("key-m")
        assertEquals(null, vm.state.value.deleteError)
        testScheduler.runCurrent()
        assertEquals(emptyList<KeyRow>(), vm.state.value.keys)
        // An earlier failure is forgotten when the screen opens again; a delete ended with the view
        // model's scope ends
        // quietly.
        keys.failure = IOException("disk")
        vm.deleteKey("key-x")
        testScheduler.runCurrent()
        assertEquals(R.string.keys_delete_busy, vm.state.value.deleteError)
        vm.clearDeleteError()
        assertEquals(null, vm.state.value.deleteError)
        keys.failure = null
        keys.importedKeys.value = listOf(ImportedSshKey("key-l", stored))
        keys.gate = CompletableDeferred()
        vm.deleteKey("key-l")
        testScheduler.runCurrent()
        backgroundScope.coroutineContext[Job]!!.children.forEach { it.cancel() }
        testScheduler.runCurrent()
        assertEquals(null, vm.state.value.deleteError)
    }

    @Test
    fun anImportUnderWayTakesNoOtherAndEndsWithoutAWord(): Unit = runTest {
        val keys = FakeImportedKeys()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val parsed = mutableListOf<String?>()
        var reply: suspend (String?) -> KeyImportResult = { passphrase ->
            if (passphrase == null) KeyImportResult.PassphraseRequired
            else KeyImportResult.Imported("key-1")
        }
        val vm =
            SshKeysViewModel(
                keys,
                PrivateKeyImporter { _, passphrase, _ ->
                    parsed += passphrase
                    reply(passphrase)
                },
                backgroundScope,
                dispatcher,
            )
        val file: () -> KeyFile = { KeyFile("key".encodeToByteArray(), null) }
        // A second import, or a second passphrase, while one is under way is ignored.
        vm.importFile("editor", file)
        vm.importFile("other") { error("read during another import") }
        testScheduler.runCurrent()
        assertEquals(KeyImportUi.Passphrase(wrong = false, "editor"), vm.state.value.import)
        vm.submitPassphrase("one")
        vm.submitPassphrase("two")
        testScheduler.runCurrent()
        assertEquals(listOf(null, "one"), parsed)
        assertEquals(KeyImportUi.Imported("key-1", "editor"), vm.state.value.import)
        vm.importShown()
        // Ended before its file is read, nothing is read.
        vm.importFile("editor") { error("read after its import ended") }
        vm.cancelImport("editor")
        testScheduler.runCurrent()
        assertEquals(KeyImportUi.Idle, vm.state.value.import)

        // A late result from a cancelled import does not replace the idle state.
        reply = {
            vm.cancelImport("editor")
            KeyImportResult.Imported("key-2")
        }

        vm.importFile("editor", file)
        testScheduler.runCurrent()
        assertEquals(KeyImportUi.Idle, vm.state.value.import)
        assertEquals(listOf(null, "one", null), parsed)
    }

    @Test
    fun keysThatCantBeReadListAsNoneUntilTheyCan(): Unit = runTest {
        var reads = 0
        val row =
            ImportedSshKey(
                "key-a",
                StoredSshKey(
                    "line",
                    "SHA256:a",
                    KeyStorage.KEYSTORE,
                    label = "Laptop",
                    type = "Ed25519",
                ),
            )
        val flaky =
            object : SshKeyCatalog by FakeImportedKeys() {
                override val importedKeys = flow {
                    if (reads++ < 9) throw IOException("unreadable")
                    emit(listOf(row))
                }
            }
        val vm =
            SshKeysViewModel(
                flaky,
                PrivateKeyImporter { _, _, _ -> error("no imports here") },
                scope = backgroundScope,
            )
        testScheduler.runCurrent()
        assertEquals(emptyList<KeyRow>(), vm.state.value.keys)
        // Each wait doubles, from 5 s to at most 64 times that: nine failed reads take 5 s × (1 + 2
        // + … + 64 + 64).
        val waits = listOf(1, 2, 4, 8, 16, 32, 64, 64).sumOf { it * KEY_LIST_RETRY_MILLIS }
        testScheduler.advanceTimeBy(waits - 1)
        assertEquals(8, reads)
        testScheduler.advanceTimeBy(KEY_LIST_RETRY_MILLIS * 64 + 2)
        assertEquals(10, reads)
        assertEquals(listOf("Laptop"), vm.state.value.keys.map { it.label })
        // The device key has neither name nor type.
        val device = StoredSshKey("line", "SHA256:d", KeyStorage.KEYSTORE)
        assertEquals("" to "", device.name to device.typeName)
    }

    @Test
    fun clearingItsStoreCancelsAnImportAndEndsTheScopeItWasGiven() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val gate = CompletableDeferred<Unit>()
            var cancelled = false
            val vm =
                SshKeysViewModel(
                    FakeImportedKeys(),
                    PrivateKeyImporter { _, _, _ ->
                        try {
                            gate.await()
                            KeyImportResult.Imported("key-1")
                        } finally {
                            cancelled = true
                        }
                    },
                    scope,
                    StandardTestDispatcher(testScheduler),
                )
            store.put("keys", vm)
            vm.importFile("editor") { KeyFile("key".encodeToByteArray(), "work.pem") }
            runCurrent()
            assertEquals(KeyImportUi.Working("editor"), vm.state.value.import)
            store.clear()
            runCurrent()
            assertTrue("the import is cancelled", cancelled)
            assertFalse("clearing the view model ends the scope it was given", scope.isActive)
        } finally {
            store.clear()
            scope.cancel()
        }
    }
}

private class FakeImportedKeys : SshKeyCatalog {
    override val importedKeys = MutableStateFlow(emptyList<ImportedSshKey>())
    val deleted = mutableListOf<String>()
    var failure: Exception? = null
    var gate: CompletableDeferred<Unit>? = null

    override suspend fun delete(keyId: String) {
        gate?.await()
        failure?.let { throw it }
        deleted += keyId
        importedKeys.value = importedKeys.value.filterNot { it.id == keyId }
    }
}
