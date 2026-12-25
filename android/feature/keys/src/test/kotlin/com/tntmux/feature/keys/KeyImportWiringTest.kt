package com.tntmux.feature.keys

import com.tntmux.core.keyvault.RecordingKeyImport
import com.tntmux.core.keyvault.TestParsedKey
import com.tntmux.core.ui.UiMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyImportWiringTest {
    @Test
    fun wrongPassphraseRemainsRetryableThroughTheRealImporter() = runTest {
        val keys = RecordingKeyImport()
        keys.releaseStorage.complete(Unit)
        val key = TestParsedKey()
        val attempts = mutableListOf<String?>()
        keys.parse = { text, passphrase ->
            assertEquals("key", text)
            attempts += passphrase
            when (passphrase) {
                null -> keys.requirePassphrase()
                "right" -> key
                else -> keys.rejectPassphrase()
            }
        }
        val viewModel =
            SshKeysViewModel(
                keys,
                keys.importer,
                backgroundScope,
                StandardTestDispatcher(testScheduler),
            )
        viewModel.importFile("editor") { KeyFile("key".encodeToByteArray(), "work.pem") }
        testScheduler.runCurrent()
        assertEquals(KeyImportUi.Passphrase(wrong = false, "editor"), viewModel.state.value.import)

        viewModel.submitPassphrase("wrong")
        testScheduler.runCurrent()
        assertEquals(KeyImportUi.Passphrase(wrong = true, "editor"), viewModel.state.value.import)
        assertEquals(0, keys.storageAttempts)

        viewModel.submitPassphrase("right")
        testScheduler.runCurrent()
        assertEquals(KeyImportUi.Imported("key-1", "editor"), viewModel.state.value.import)
        assertEquals(listOf(null, "wrong", "right"), attempts)
        assertEquals(listOf("work.pem"), keys.storedLabels)
        assertWiped(key)
    }

    @Test
    fun parserCancellationWhileTheImportIsActiveAllowsAnotherFile() = runTest {
        val keys = RecordingKeyImport()
        keys.releaseStorage.complete(Unit)
        val key = TestParsedKey()
        keys.parse = { text, _ ->
            if (text == "cancelled") throw CancellationException("cancelled parse")
            key
        }
        val viewModel =
            SshKeysViewModel(
                keys,
                keys.importer,
                backgroundScope,
                StandardTestDispatcher(testScheduler),
            )
        viewModel.importFile("editor") { KeyFile("cancelled".encodeToByteArray(), null) }
        testScheduler.runCurrent()
        assertEquals(
            KeyImportUi.Failed(UiMessage.Resource(R.string.keys_not_private_key), "editor"),
            viewModel.state.value.import,
        )
        assertEquals(0, keys.storageAttempts)

        viewModel.importFile("editor") { KeyFile("key".encodeToByteArray(), null) }
        testScheduler.runCurrent()
        assertEquals(KeyImportUi.Imported("key-1", "editor"), viewModel.state.value.import)
        assertEquals(1, keys.storageAttempts)
        assertWiped(key)
    }

    @Test
    fun cancellingKeyImportDuringParseOrStorageWipesItAndLeavesNothingStored() = runTest {
        val keys = RecordingKeyImport()
        val viewModel =
            SshKeysViewModel(
                keys,
                keys.importer,
                backgroundScope,
                StandardTestDispatcher(testScheduler),
            )
        val file = { KeyFile("key".encodeToByteArray(), "work.pem") }

        val beforeStorage = TestParsedKey()
        keys.parse = { _, _ ->
            viewModel.cancelImport("editor")
            beforeStorage
        }
        viewModel.importFile("editor", file)
        testScheduler.runCurrent()
        assertEquals(KeyImportUi.Idle, viewModel.state.value.import)
        assertEquals(0, keys.storageAttempts)
        assertTrue(keys.storedLabels.isEmpty())
        assertWiped(beforeStorage)

        val duringStorage = TestParsedKey()
        keys.parse = { _, _ -> duringStorage }
        viewModel.importFile("editor", file)
        testScheduler.runCurrent()
        assertEquals(KeyImportUi.Working("editor"), viewModel.state.value.import)
        assertEquals(1, keys.storageAttempts)
        assertArrayEquals(byteArrayOf(7, 7), duringStorage.privateKey)
        viewModel.cancelImport("editor")
        keys.releaseStorage.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(KeyImportUi.Idle, viewModel.state.value.import)
        assertTrue(keys.storedLabels.isEmpty())
        assertWiped(duringStorage)
    }

    private fun assertWiped(key: TestParsedKey) {
        assertArrayEquals(byteArrayOf(0, 0), key.privateKey)
        assertArrayEquals(byteArrayOf(0), key.seed)
    }
}
