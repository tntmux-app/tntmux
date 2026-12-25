package com.tntmux

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedHost
import com.tntmux.core.testing.SessionListTestTrust
import com.tntmux.core.testing.host
import com.tntmux.core.testing.unavailableSessionRecovery
import com.tntmux.core.ui.signInMessage
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.WorkspacePhase
import com.tntmux.core.workspace.signInHost
import com.tntmux.feature.desktop.TilePicker
import com.tntmux.feature.sessions.SessionListViewModelFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class AppNavigationServiceTest : AppRobolectricHostTest() {
    @Test
    fun openTilePickerShowsSignInWhileTheConnectionWaits() {
        val saved =
            desktopCollection().let { it.copy(autoResume = false, tiles = it.tiles.take(1)) }
        val routes = SavedNavigationFixture(saved, presented = true)
        val check = CompletableDeferred<Unit>()
        val listing = CompletableDeferred<List<SessionSummary>>()
        val host = host()
        val link = "https://login.tailscale.com/a/held"
        try {
            compose.runOnUiThread {
                routes.catalog.value = HostCatalog(hosts = listOf(host))
                routes.checkGate = check
            }
            routes.render(SessionService { listing.await() })
            routes.request(DesktopRequest.Connections)
            compose.onNodeWithText("Connections").assertIsDisplayed()
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithContentDescription("Loading sessions").assertExists()
            compose.runOnIdle { routes.owner.resume() }
            compose.waitUntil(3_000) {
                routes.owner.controller("a")?.state?.value == TerminalUiState.Attaching
            }

            compose.runOnIdle {
                assertEquals(0, routes.raw.openCalls)
                routes.raw.signIns.value = mapOf(host.signInHost to link)
                routes.notificationsGranted.value = false
            }
            compose
                .onNodeWithText("Notifications are off. Tap here to turn them on.")
                .assertIsDisplayed()
            compose.onNodeWithText(activity.get().resources.signInMessage(link)).assertIsDisplayed()

            compose.runOnIdle {
                routes.raw.signIns.value = emptyMap()
                routes.notificationsGranted.value = true
                check.complete(Unit)
            }
            compose.waitUntil(3_000) {
                routes.owner.controller("a")?.state?.value is TerminalUiState.Live
            }
            compose
                .onNodeWithText(activity.get().resources.signInMessage(link))
                .assertDoesNotExist()
            compose.onNodeWithContentDescription("Loading sessions").assertExists()
            compose.runOnIdle { assertEquals(1, routes.raw.openCalls) }
        } finally {
            compose.runOnUiThread {
                check.cancel()
                listing.cancel()
                activity.get().setContent {}
                routes.close()
            }
        }
    }

    @Test
    fun aRefusedWorkspaceStartShowsItsError() {
        val routes = SavedNavigationFixture(desktopCollection().copy(autoResume = false))
        try {
            // Android holds the foreground start, then refuses it, as WorkspaceService reports.
            routes.startService = {}
            routes.render()
            compose.runOnIdle { routes.owner.resume() }
            compose.waitUntil(3_000) {
                routes.workspace.state.value.phase == WorkspacePhase.STARTING
            }
            compose.runOnIdle {
                routes.workspace.serviceStartFailed(routes.workspace.state.value.epoch)
            }
            compose
                .onNodeWithText(
                    "Android could not start the foreground workspace. Try connecting again.",
                )
                .assertIsDisplayed()
        } finally {
            compose.runOnUiThread {
                activity.get().setContent {}
                routes.close()
            }
        }
    }

    @Test
    fun theNextSessionRouteUsesTheCurrentNavigationServices() {
        val saved = desktopCollection().copy(autoResume = false)
        val original = SavedNavigationFixture(saved)
        val replacement = SavedNavigationFixture(saved)
        val replacementHost = host().copy(displayName = "Replacement host")
        val hosts = mutableStateOf(original.hosts)
        val keys = mutableStateOf(original.sshKeys)
        val terminals = mutableStateOf(original.raw)
        val listing = CompletableDeferred<List<SessionSummary>>()
        fun factory(sessions: SessionService): (SavedHost) -> ViewModelProvider.Factory =
            { selected ->
                SessionListViewModelFactory(
                    selected,
                    sessions,
                    SessionListTestTrust,
                    ::unavailableSessionRecovery,
                )
            }
        val sessions =
            mutableStateOf(factory(SessionService { error("Listing before the host changes") }))
        val link = "https://login.tailscale.com/a/replacement"
        try {
            onMain {
                original.catalog.value = HostCatalog(hosts = listOf(host()))
                replacement.catalog.value = HostCatalog(hosts = listOf(replacementHost))
                replacement.raw.signIns.value = mapOf(replacementHost.signInHost to link)
            }
            val requests = MutableSharedFlow<DesktopRequest>(extraBufferCapacity = 1)
            val picker =
                TilePicker(
                    RuntimeEnvironment.getApplication().resources,
                    original.owner,
                    PickerTargets(),
                    original.tasks,
                )
            content {
                MaterialTheme {
                    TntmuxNavigation(
                        hosts.value,
                        sessions.value,
                        sshKeysViewModel = keys.value,
                        terminalService = terminals.value,
                        onEnableNotifications = {},
                        collection = original.owner,
                        tilePicker = picker,
                        desktopRequests = requests,
                    )
                }
            }
            // A tile's Another host… lists the hosts.
            compose.runOnIdle { check(requests.tryEmit(DesktopRequest.ChooseHost(saved.tiles[0]))) }
            compose.onNodeWithContentDescription("Open sessions for Host").assertIsDisplayed()
            compose.runOnIdle { hosts.value = replacement.hosts }
            compose
                .onNodeWithContentDescription("Open sessions for Replacement host")
                .assertIsDisplayed()
            compose.runOnIdle { keys.value = replacement.sshKeys }
            compose.runOnIdle { sessions.value = factory(SessionService { listing.await() }) }
            compose.runOnIdle { terminals.value = replacement.raw }
            compose
                .onNodeWithContentDescription("Open sessions for Replacement host")
                .performClick()
            compose.onNodeWithText(activity.get().resources.signInMessage(link)).assertIsDisplayed()
            compose.onNodeWithContentDescription("Loading sessions").assertIsDisplayed()
        } finally {
            compose.runOnUiThread {
                listing.cancel()
                activity.get().setContent {}
                original.close()
                replacement.close()
            }
        }
    }
}
