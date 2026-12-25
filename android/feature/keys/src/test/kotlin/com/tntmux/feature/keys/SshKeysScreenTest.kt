package com.tntmux.feature.keys

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.tntmux.core.keyvault.DeviceKeyInfo
import com.tntmux.core.keyvault.KeyStorage
import com.tntmux.core.testing.ComposeHostTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Real Compose semantics/actions on one pinned, offline local Android runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class SshKeysScreenTest : ComposeHostTest() {
    @Test
    fun theSshKeysScreenCopiesDeletesAndImportsTheAppsKeys() {
        val keys = mutableStateOf(com.tntmux.feature.keys.SshKeysUi())
        val keyUses = mutableStateOf<Map<String, Int>?>(null)
        val deviceKey = mutableStateOf<DeviceKeyInfo?>(null)
        val actions = SshKeyActionsRecorder()
        var command: String? = null
        var backs = 0
        content {
            MaterialTheme {
                SshKeysScreen(
                    keys.value,
                    keyUses.value,
                    deviceKey.value,
                    { command },
                    actions,
                    { backs++ },
                )
            }
        }
        fun clip() = compose.runOnIdle {
            (activity.get().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .primaryClip!!
                .getItemAt(0)
                .text
                .toString()
        }
        // Opening the screen forgets an earlier visit's failed delete.
        compose.runOnIdle { assertEquals(1, actions.clears) }
        // This phone's key: nothing said of it until the hosts load; its command makes it, or says
        // it can't.
        compose.onNodeWithText("Made the first time its command is copied.").assertDoesNotExist()
        compose.onNodeWithText("No SSH keys imported yet.").assertIsDisplayed()
        compose.onNodeWithText("Copy key-install command").performClick()
        compose.onNodeWithText("Device key is unavailable").assertIsDisplayed()
        command = "ssh-key-install-exact"
        compose.onNodeWithText("Copy key-install command").performClick()
        compose
            .onNodeWithText(
                "Key-install command copied — paste it into sh, bash or zsh on the host",
            )
            .assertIsDisplayed()
        assertEquals("ssh-key-install-exact", clip())
        // Before the hosts load, Delete can't say how many use the key.
        val spare =
            com.tntmux.feature.keys.KeyRow(
                "key-s",
                "Spare",
                "RSA 3072",
                "SHA256:s",
                KeyStorage.KEYSTORE,
                "ssh-rsa AAAAs",
            )
        compose.runOnIdle { keys.value = com.tntmux.feature.keys.SshKeysUi(listOf(spare)) }
        compose.onNodeWithContentDescription("Delete Spare").performScrollTo().performClick()
        compose.onNodeWithText("Hosts that use it will ask for another key.").assertIsDisplayed()
        // The card and the question both say which key it is.
        compose.onAllNodesWithText("RSA 3072 · SHA256:s").assertCountEquals(2)
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle {
            keyUses.value = emptyMap()
        }
        compose.onNodeWithText("Made the first time its command is copied.").assertIsDisplayed()

        // Made, it says which it is and where it's kept. Each imported key shows its type,
        // fingerprint and where it's
        // kept, and copies its public line.
        val laptop =
            com.tntmux.feature.keys.KeyRow(
                "key-a",
                "Laptop",
                "ECDSA P-256",
                "SHA256:a",
                KeyStorage.KEYSTORE,
                "ecdsa-sha2-nistp256 AAAAa",
            )
        val phone =
            com.tntmux.feature.keys.KeyRow(
                "key-z",
                "Phone",
                "Ed25519",
                "SHA256:z",
                KeyStorage.ENCRYPTED,
                "ssh-ed25519 AAAAz",
            )
        compose.runOnIdle {
            keyUses.value = mapOf("key-a" to 2, "key-z" to 1)
            deviceKey.value = DeviceKeyInfo("SHA256:device", KeyStorage.KEYSTORE)
            keys.value = com.tntmux.feature.keys.SshKeysUi(listOf(laptop, phone, spare))
        }
        compose
            .onNodeWithText("Device key SHA256:device\nKept in this phone's secure hardware.")
            .assertIsDisplayed()
        compose.onNodeWithText("No SSH keys imported yet.").assertDoesNotExist()
        compose.onNodeWithText("ECDSA P-256 · SHA256:a").assertIsDisplayed()
        compose
            .onNodeWithText(
                "This phone's secure hardware can't hold this key type, so it's encrypted with a hardware key instead.",
            )
            .assertIsDisplayed()
        compose
            .onNodeWithContentDescription("Copy public key of Phone")
            .performScrollTo()
            .performClick()
        compose.onNodeWithText("Public key copied").performScrollTo().assertIsDisplayed()
        assertEquals("ssh-ed25519 AAAAz", clip())

        // Delete asks first and says how many hosts would ask for another key; Cancel or Back
        // keeps the key.
        compose.onNodeWithContentDescription("Delete Laptop").performScrollTo().performClick()
        compose.onNodeWithText("Delete “Laptop”?").assertIsDisplayed()
        compose.onNodeWithText("2 hosts use it, and will ask for another key.").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Delete “Laptop”?").assertDoesNotExist()
        compose.onNodeWithContentDescription("Delete Spare").performScrollTo().performClick()
        compose.onNodeWithText("No host uses it.").assertIsDisplayed()
        compose.runOnIdle { dialogHost!!.requestDismiss() }
        compose.onNodeWithText("Delete “Spare”?").assertDoesNotExist()
        compose.onNodeWithContentDescription("Delete Phone").performScrollTo().performClick()
        compose.onNodeWithText("1 host uses it, and will ask for another key.").assertIsDisplayed()
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete “Phone”?").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("key-z"), actions.deleted) }
        // A key gone meanwhile takes its question with it; a delete that failed says so.
        compose.onNodeWithContentDescription("Delete Laptop").performScrollTo().performClick()
        compose.onNodeWithText("Delete “Laptop”?").assertIsDisplayed()
        compose.runOnIdle {
            keys.value =
                com.tntmux.feature.keys.SshKeysUi(
                    listOf(spare),
                    deleteError = R.string.keys_delete_busy,
                )
        }
        compose.onNodeWithText("Delete “Laptop”?").assertDoesNotExist()
        compose
            .onNodeWithText("The key can't be deleted right now. Try again.")
            .performScrollTo()
            .assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("key-z"), actions.deleted) }

        // Import key… imports here too; the new key just joins the list, chosen for nothing.
        compose.onNodeWithText("Import key…").performScrollTo().performClick()
        val picker = compose.runOnIdle { shadowOf(activity.get()).nextStartedActivityForResult }
        val uri = Uri.parse("content://keys.test/id_spare")
        compose.runOnIdle {
            shadowOf(activity.get().contentResolver)
                .registerInputStream(
                    uri,
                    java.io.ByteArrayInputStream("key text".encodeToByteArray()),
                )
            shadowOf(activity.get())
                .receiveResult(picker.intent, android.app.Activity.RESULT_OK, Intent().setData(uri))
        }
        val owner = compose.runOnIdle { actions.owners.single() }
        compose.runOnIdle {
            keys.value =
                com.tntmux.feature.keys.SshKeysUi(
                    listOf(spare),
                    com.tntmux.feature.keys.KeyImportUi.Imported("key-s", owner),
                )
        }
        compose.runOnIdle { assertEquals(1, actions.shown) }
        compose.onNodeWithText("Back").performClick()
        compose.runOnIdle { assertEquals(1, backs) }
    }
}

/** Records the SSH keys screen's delete and import actions. */
private class SshKeyActionsRecorder : SshKeyActions {
    val owners = mutableListOf<String>()
    val deleted = mutableListOf<String>()
    var clears = 0
    var shown = 0

    override fun deleteKey(keyId: String) {
        deleted += keyId
    }

    override fun clearDeleteError() {
        clears++
    }

    override fun importFile(owner: String, read: () -> KeyFile) {
        owners += owner
    }

    override fun submitPassphrase(passphrase: String) = error("Unexpected passphrase submission")

    override fun cancelImport(owner: String) = error("Unexpected import cancellation")

    override fun importShown() {
        shown++
    }
}
