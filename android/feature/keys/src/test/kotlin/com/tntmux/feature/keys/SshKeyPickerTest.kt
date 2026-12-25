package com.tntmux.feature.keys

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.tntmux.core.keyvault.KeyStorage
import com.tntmux.core.testing.ComposeHostTest
import com.tntmux.core.ui.UiMessage
import java.io.ByteArrayInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class SshKeyPickerTest : ComposeHostTest() {
    @Test
    fun thePickerOpensAFileAndChoosesOnlyItsOwnCompletedImport() {
        val keys = mutableStateOf(SshKeysUi())
        val chosen = mutableStateOf<String?>(null)
        val imports = PickerImportRecorder()
        content {
            MaterialTheme {
                Column {
                    SshKeyPicker(
                        keys.value,
                        chosen.value,
                        null,
                        true,
                        { chosen.value = it },
                        imports,
                    )
                }
            }
        }
        // Import key… opens the system's file picker for any file. A picker closed without one
        // imports nothing; the
        // file it gives is what the import reads.
        compose.onNodeWithText("Import key…").performClick()
        val closed = compose.runOnIdle { shadowOf(activity.get()).nextStartedActivityForResult }
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, closed.intent.action)
        assertArrayEquals(
            arrayOf("*/*"),
            closed.intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES),
        )
        compose.runOnIdle {
            shadowOf(activity.get()).receiveResult(closed.intent, Activity.RESULT_CANCELED, null)
        }
        compose.runOnIdle { assertTrue(imports.owners.isEmpty()) }
        compose.onNodeWithText("Import key…").performClick()
        val picker = compose.runOnIdle { shadowOf(activity.get()).nextStartedActivityForResult }
        val uri = Uri.parse("content://keys.test/id_ed25519")
        compose.runOnIdle {
            shadowOf(activity.get().contentResolver)
                .registerInputStream(uri, ByteArrayInputStream("key text".encodeToByteArray()))
            shadowOf(activity.get())
                .receiveResult(picker.intent, Activity.RESULT_OK, Intent().setData(uri))
        }
        val owner = compose.runOnIdle { imports.owners.single() }
        val file = imports.reads.single()()
        assertEquals("key text", file.bytes.decodeToString())
        assertEquals(null, file.name)

        // An encrypted key asks for its passphrase, sends it once, and says when it was wrong; Back
        // or Cancel ends the
        // import.
        fun show(import: KeyImportUi, list: List<KeyRow> = emptyList()) = compose.runOnIdle {
            keys.value = SshKeysUi(list, import)
        }
        show(KeyImportUi.Working(owner))
        compose.onNodeWithText("Importing…").assertIsNotEnabled()
        show(KeyImportUi.Passphrase(wrong = false, owner))
        compose.onNodeWithText("Key passphrase").assertIsDisplayed()
        compose.onNodeWithText("Wrong passphrase").assertDoesNotExist()
        compose.onNodeWithText("Import").assertIsNotEnabled()
        compose
            .onNode(hasSetTextAction() and hasText("Passphrase"))
            .performTextReplacement("test words")
        compose.onNodeWithText("Import").performClick()
        compose.runOnIdle { assertEquals(listOf("test words"), imports.passphrases) }
        show(KeyImportUi.Passphrase(wrong = true, owner))
        compose.onNodeWithText("Wrong passphrase").assertIsDisplayed()
        compose.runOnIdle { dialogHost!!.requestDismiss() }
        compose.runOnIdle { assertEquals(listOf(owner), imports.cancels) }
        show(KeyImportUi.Passphrase(wrong = false, owner))
        compose.onAllNodesWithText("Cancel").onLast().performClick()
        compose.runOnIdle { assertEquals(listOf(owner, owner), imports.cancels) }

        // Its refusal shows here; another screen's import, gone with its screen, ends unshown.
        show(KeyImportUi.Failed(UiMessage.Resource(R.string.keys_named_key_type, "Ed448"), owner))
        compose
            .onNodeWithText("Ed448 keys aren't supported. Use an Ed25519 key instead.")
            .assertIsDisplayed()
        compose.onNodeWithText("Import key…").assertIsEnabled()
        show(KeyImportUi.Passphrase(wrong = false, "another"))
        compose.onNodeWithText("Key passphrase").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(owner, owner, "another"), imports.cancels) }

        // The key its import made is chosen, and says where it's kept; another screen's import
        // chooses nothing here.
        val laptop =
            KeyRow(
                "key-a",
                "Laptop",
                "ECDSA P-256",
                "SHA256:a",
                KeyStorage.KEYSTORE,
                "ecdsa-sha2-nistp256 AAAAa",
            )
        val phone =
            KeyRow(
                "key-z",
                "Phone",
                "Ed25519",
                "SHA256:z",
                KeyStorage.ENCRYPTED,
                "ssh-ed25519 AAAAz",
            )
        show(KeyImportUi.Imported("key-a", "another"), listOf(laptop, phone))
        compose.runOnIdle {
            assertEquals(listOf(owner, owner, "another", "another"), imports.cancels)
            assertEquals(null, chosen.value)
        }
        compose.onNodeWithText("Kept in this phone's secure hardware.").assertDoesNotExist()
        show(KeyImportUi.Imported("key-z", owner), listOf(laptop, phone))
        compose.runOnIdle {
            assertEquals(1, imports.shown)
            assertEquals("key-z", chosen.value)
        }
        compose
            .onNodeWithText(
                "This phone's secure hardware can't hold this key type, so it's encrypted with a hardware key instead.",
            )
            .assertIsDisplayed()
        compose.onNodeWithText("Ed25519 · SHA256:z").assertIsDisplayed()
    }
}

private class PickerImportRecorder : KeyImportActions {
    val owners = mutableListOf<String>()
    val reads = mutableListOf<() -> KeyFile>()
    val passphrases = mutableListOf<String>()
    val cancels = mutableListOf<String>()
    var shown = 0

    override fun importFile(owner: String, read: () -> KeyFile) {
        owners += owner
        reads += read
    }

    override fun submitPassphrase(passphrase: String) {
        passphrases += passphrase
    }

    override fun cancelImport(owner: String) {
        cancels += owner
    }

    override fun importShown() {
        shown++
    }
}
