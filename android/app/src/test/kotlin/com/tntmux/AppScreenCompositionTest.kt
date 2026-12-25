package com.tntmux

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.tntmux.core.connections.SessionTrustHardFail
import com.tntmux.core.keyvault.KeyStorage
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.HostDraft
import com.tntmux.feature.hosts.HostsUiState
import com.tntmux.feature.hosts.SaveResult
import com.tntmux.feature.keys.KeyFile
import com.tntmux.feature.keys.KeyImportUi
import com.tntmux.feature.keys.KeyRow
import com.tntmux.feature.keys.SshKeyActions
import com.tntmux.feature.keys.SshKeysScreen
import com.tntmux.feature.keys.SshKeysUi
import com.tntmux.feature.sessions.SessionListUiState
import com.tntmux.ffi.HostKeyFirstContact
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CompletableDeferred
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
class AppScreenCompositionTest : AppRobolectricHostTest() {
    @Test
    fun withoutImportActionsTheHostEditorShowsNoImportButton() {
        hosts(HostsUiState.Ready(emptyList(), emptyList(), false))
        compose.onNodeWithText("Add host").performClick()
        compose.onNodeWithText("SSH key").performScrollTo().performClick()
        compose.onNodeWithText("No SSH keys imported yet.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Import key…").assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
    }

    @Test
    fun anSshKeyHostChoosesOrImportsItsKeyAndIsntSavedWithoutOne() {
        val submitted = mutableListOf<HostDraft>()
        val saving = CompletableDeferred<SaveResult>()
        val keys = mutableStateOf(SshKeysUi())
        val imports = HostKeyImportRecorder()
        content {
            MaterialTheme {
                SshKeysScreen(keys.value, emptyMap(), null, { null }, imports, {})
            }
        }
        compose.onNodeWithText("SSH keys").assertIsDisplayed()
        chooseImportFile()
        val settingsOwner = compose.runOnIdle { imports.owners.single() }

        val state =
            hosts(
                HostsUiState.Ready(emptyList(), emptyList(), false),
                onSave = {
                    submitted += it
                    saving.await()
                },
                keys = keys,
                keyImport = imports,
            )
        compose.onNodeWithText("Add host").performClick()
        compose.onNodeWithText("Name").performTextReplacement("Work")
        compose.onNodeWithText("Host or MagicDNS name").performTextReplacement("work.tail")
        compose.onNodeWithText("SSH user").performTextReplacement("tim")
        compose.onNodeWithText("SSH key").performScrollTo().performClick()
        compose.onNodeWithText("No SSH keys imported yet.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Choose or import an SSH key").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertTrue(submitted.isEmpty()) }

        chooseImportFile()
        val editorOwner = compose.runOnIdle { imports.owners.drop(1).single() }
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
        compose.runOnIdle {
            keys.value =
                SshKeysUi(listOf(laptop, phone), KeyImportUi.Imported("key-a", settingsOwner))
        }
        compose.onNodeWithText("Laptop").performScrollTo().assertIsNotSelected()
        compose.onNodeWithText("Kept in this phone's secure hardware.").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, imports.shown)
            assertEquals(listOf(settingsOwner), imports.cancels)
            keys.value =
                SshKeysUi(listOf(laptop, phone), KeyImportUi.Imported("key-z", editorOwner))
        }
        compose.runOnIdle { assertEquals(1, imports.shown) }
        compose
            .onNodeWithText(
                "This phone's secure hardware can't hold this key type, so it's encrypted with a hardware key instead.",
            )
            .performScrollTo()
            .assertIsDisplayed()
        // Another is chosen by tapping it, and saved with the host; while it saves, no key can be
        // chosen.
        compose.onNodeWithText("Laptop").performScrollTo().performClick()
        compose
            .onNodeWithText("Kept in this phone's secure hardware.")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Phone").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(AuthFlavor.SSH_KEY, submitted.single().authFlavor)
            assertEquals("key-a", submitted.single().keyId)
            saving.complete(SaveResult.Saved)
        }
        compose.onNodeWithText("Phone").assertDoesNotExist()
        compose.runOnIdle {
            state.value =
                HostsUiState.Ready(
                    listOf(alpha.copy(authFlavor = AuthFlavor.SSH_KEY, keyId = "key-a")),
                    emptyList(),
                    false,
                )
        }
        compose.onNodeWithText("SSH key").assertIsDisplayed()
    }

    @Test
    fun theSessionListUsesTheAppTrustPanelsAndActions() {
        val calls = mutableListOf<String>()
        val contact =
            HostKeyFirstContact(
                "alpha.tail",
                22u,
                "ssh-ed25519",
                "SHA256:new",
                "ssh-ed25519 AAAA",
                emptyList(),
            )
        val state = sessions(SessionListUiState.TrustPrompt(alpha, contact), calls, mutableListOf())
        compose.onNodeWithText("Pin & connect").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle {
            assertEquals(listOf("accept", "cancel"), calls)
            state.value =
                SessionListUiState.TrustHardFail(
                    alpha,
                    SessionTrustHardFail(
                        "alpha.tail",
                        22u,
                        "ssh-ed25519",
                        listOf("SHA256:old"),
                        "SHA256:new",
                        false,
                    ),
                )
        }
        compose.onNodeWithText("Pinned: SHA256:old").assertIsDisplayed()
        compose.onNodeWithText("Presented: SHA256:new").assertIsDisplayed()
        compose.onNodeWithText("Host key settings").performClick()
        compose.runOnIdle { assertEquals(listOf("accept", "cancel", "settings"), calls) }
    }

    private fun chooseImportFile() {
        compose.onNodeWithText("Import key…").performScrollTo().performClick()
        val picker = compose.runOnIdle { shadowOf(activity.get()).nextStartedActivityForResult }
        val uri = Uri.parse("content://keys.test/id_ed25519")
        compose.runOnIdle {
            shadowOf(activity.get().contentResolver)
                .registerInputStream(
                    uri,
                    ByteArrayInputStream("key text".encodeToByteArray()),
                )
            shadowOf(activity.get())
                .receiveResult(picker.intent, Activity.RESULT_OK, Intent().setData(uri))
        }
    }
}

/** Records import actions from the keys screen and host editor. */
private class HostKeyImportRecorder : SshKeyActions {
    val owners = mutableListOf<String>()
    val cancels = mutableListOf<String>()
    var shown = 0

    override fun importFile(owner: String, read: () -> KeyFile) {
        owners += owner
    }

    override fun submitPassphrase(passphrase: String) = error("Unexpected passphrase")

    override fun cancelImport(owner: String) {
        cancels += owner
    }

    override fun importShown() {
        shown++
    }

    override fun deleteKey(keyId: String) = error("Unexpected delete")

    override fun clearDeleteError() = Unit
}
