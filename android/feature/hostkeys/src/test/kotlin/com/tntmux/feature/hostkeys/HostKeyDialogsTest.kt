package com.tntmux.feature.hostkeys

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.tntmux.core.connections.HostKeyFailureState
import com.tntmux.core.connections.TrustPromptState
import com.tntmux.core.testing.ComposeHostTest
import com.tntmux.ffi.HostKeyFirstContact
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class HostKeyDialogsTest : ComposeHostTest() {
    @Test
    fun firstContactRequiresExplicitTrustAndWarnsOfAnAlgorithmChange() {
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
        val state = mutableStateOf(TrustPromptState(contact))
        content {
            MaterialTheme {
                TrustPromptDialog(state.value, { calls += "accept" }, { calls += "cancel" })
            }
        }
        compose.onNodeWithText("First connection").assertIsDisplayed()
        compose.onNodeWithText("Fingerprint: SHA256:new").assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<String>(), calls) }
        compose.onNodeWithText("Pin & connect").performClick()
        compose.runOnIdle { assertEquals(listOf("accept"), calls) }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle {
            assertEquals(listOf("accept", "cancel"), calls)
            state.value = TrustPromptState(contact.copy(knownOtherAlgorithms = listOf("ssh-rsa")))
        }
        compose.onNodeWithText("Host key type warning").assertIsDisplayed()
        compose
            .onNodeWithText(
                "This host is already pinned with ssh-rsa, but is now presenting a ssh-ed25519 key.",
            )
            .assertIsDisplayed()
    }

    @Test
    fun mismatchAndRevocationOfferHostSettingsWithoutAcceptance() {
        val mismatch =
            HostKeyFailureState(
                "alpha.tail",
                22u,
                "ssh-ed25519",
                listOf("SHA256:old"),
                "SHA256:new",
            )
        val state = mutableStateOf(mismatch)
        val calls = mutableListOf<String>()
        content {
            MaterialTheme {
                HostKeyHardFail(state.value, { calls += "back" }, { calls += "settings" })
            }
        }
        compose.onNodeWithText("Host key mismatch").assertIsDisplayed()
        compose.onNodeWithText("Pinned: SHA256:old").assertIsDisplayed()
        compose.onNodeWithText("Presented: SHA256:new").assertIsDisplayed()
        compose.onNodeWithText("Pin & connect").assertDoesNotExist()
        compose.onNodeWithText("Host key settings").performClick()
        compose.runOnIdle { state.value = mismatch.copy(expected = emptyList(), revoked = true) }
        compose.onNodeWithText("Revoked host key").assertIsDisplayed()
        compose.onNodeWithText("Presented: SHA256:new").assertIsDisplayed()
        compose.onNodeWithText("Pin & connect").assertDoesNotExist()
        compose.onNodeWithText("Host key settings").performClick()
        compose.runOnIdle { assertEquals(listOf("settings", "settings"), calls) }
    }
}
