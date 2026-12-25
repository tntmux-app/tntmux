package com.tntmux.feature.hostkeys

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.tntmux.core.model.SavedHost
import com.tntmux.core.testing.ComposeHostTest
import com.tntmux.core.testing.NoSignIns
import com.tntmux.core.testing.host
import com.tntmux.core.workspace.TerminalConnection
import com.tntmux.core.workspace.TerminalListener
import com.tntmux.core.workspace.TerminalService
import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.HostPin
import com.tntmux.ffi.SessionIdentity
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Real Compose semantics/actions on one pinned, offline local Android runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class HostPinsScreenTest : ComposeHostTest() {
    @Test
    fun hostPinsScreenFollowsAnEditedHostWithoutShowingItsOldPins() {
        val loads = mutableListOf<String>()
        // The edited address's pins wait, so the handoff shows.
        val edited = CompletableDeferred<Unit>()
        val service =
            object : TerminalService {
                override val signIns = NoSignIns

                override suspend fun openChecked(
                    host: SavedHost,
                    sessionId: ULong,
                    expected: SessionIdentity?,
                    listener: TerminalListener,
                ): TerminalConnection = error("unused")

                override suspend fun suspendConnections() = Unit

                override suspend fun acceptHostKey(contact: HostKeyFirstContact) = false

                override suspend fun listHostPins(host: SavedHost): List<HostPin> {
                    loads += host.address
                    if (host.address == "alpha2.tail") edited.await()
                    return listOf(
                        HostPin(
                            host.address,
                            host.port.toUShort(),
                            "ssh-ed25519",
                            "SHA256:${host.address}",
                            "2026-10-23",
                        ),
                    )
                }

                override suspend fun removeHostPin(pin: HostPin) = Unit
            }
        val host = mutableStateOf(alpha)
        content { MaterialTheme { HostPinsScreen(host.value, service, onBack = {}) } }
        compose.onNodeWithText("SHA256:alpha.tail").assertIsDisplayed()
        // An edited address reloads; the old address's pins never show under the new one.
        compose.runOnIdle { host.value = alpha.copy(address = "alpha2.tail") }
        compose.onNodeWithContentDescription("Loading host pins").assertIsDisplayed()
        compose.onNodeWithText("SHA256:alpha.tail").assertDoesNotExist()
        compose.runOnIdle { edited.complete(Unit) }
        compose.onNodeWithText("SHA256:alpha2.tail").assertIsDisplayed()
        compose.onNodeWithText("Alpha · alpha2.tail:22").assertIsDisplayed()
        compose.onNodeWithText("SHA256:alpha.tail").assertDoesNotExist()
        // Another host is a screen of its own.
        compose.runOnIdle { host.value = SavedHost("beta-id", "Beta", "beta.tail", port = 2222) }
        compose.onNodeWithText("SHA256:beta.tail").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("alpha.tail", "alpha2.tail", "beta.tail"), loads) }
    }

    @Test
    fun pinPresentationShowsExactIdentityAndRequiresExplicitConfirmation() {
        val pin = HostPin("alpha.tail", 22u, "ssh-ed25519", "SHA256:exact", "2026-10-11")
        val state = mutableStateOf<HostPinsUiState>(HostPinsUiState.Loading(alpha))
        val selected = mutableListOf<HostPin>()
        val calls = mutableListOf<String>()
        content {
            MaterialTheme {
                HostPinsContent(
                    state.value,
                    { calls += "back" },
                    { calls += "retry" },
                    { selected += it },
                    { calls += "confirm" },
                    { calls += "dismiss" },
                )
            }
        }
        compose.onNodeWithContentDescription("Loading host pins").assertIsDisplayed()
        compose.runOnIdle { state.value = HostPinsUiState.Failed(alpha) }
        compose.onNodeWithText("Host pins could not be loaded safely.").assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        compose.runOnIdle { state.value = HostPinsUiState.Ready(alpha, emptyList()) }
        compose.onNodeWithText("No host keys are pinned for this host.").assertIsDisplayed()
        compose.runOnIdle {
            state.value = HostPinsUiState.Ready(alpha, listOf(pin), removeFailed = true)
        }
        compose.onNodeWithText("Alpha · alpha.tail:22").assertIsDisplayed()
        compose.onNodeWithText("ssh-ed25519").assertIsDisplayed()
        compose.onNodeWithText("SHA256:exact").assertIsDisplayed()
        compose.onNodeWithText("Pinned 2026-10-11").assertIsDisplayed()
        compose.onNodeWithText("The selected host pin was not removed.").assertIsDisplayed()
        compose.onNodeWithText("Remove pin…").performClick()
        compose.runOnIdle {
            assertEquals(listOf(pin), selected)
            assertEquals(listOf("retry"), calls)
            state.value = HostPinsUiState.Ready(alpha, listOf(pin), confirming = pin)
        }
        compose.onNodeWithText("Remove this host pin?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Remove pin").performClick()
        compose.runOnIdle {
            assertEquals(listOf("retry", "dismiss", "confirm"), calls)
            state.value = HostPinsUiState.Ready(alpha, listOf(pin), removing = true)
        }
        compose.onNodeWithContentDescription("Removing host pin").assertIsDisplayed()
        compose.onNodeWithText("Remove pin…").assertIsNotEnabled()
        compose.onNodeWithText("Back").performClick()
        compose.runOnIdle { assertEquals("back", calls.last()) }
    }
}
