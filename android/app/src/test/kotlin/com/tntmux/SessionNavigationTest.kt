package com.tntmux

import android.content.Intent
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.SessionTrustHardFail
import com.tntmux.core.connections.SessionTrustRequired
import com.tntmux.core.connections.WindowList
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.connections.userMessage
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.testing.firstContact
import com.tntmux.core.testing.host
import com.tntmux.core.testing.session
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.core.ui.signInMessage
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.WorkspacePhase
import com.tntmux.core.workspace.signInHost
import com.tntmux.feature.sessions.SessionListScreen
import com.tntmux.feature.sessions.SessionListUiState
import com.tntmux.ffi.SessionSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
class SessionNavigationTest : AppRobolectricHostTest() {
    @Test
    fun legacyTilePresentationRequiresSavedTargetAndDurableFocusBeforeNavigation() {
        val f = SavedNavigationFixture(twoTileCollection().copy(autoResume = false))
        val oldKey = TileRoute("missing")
        val json = kotlinx.serialization.json.Json
        val restoredKey =
            json.decodeFromString(
                TileRoute.serializer(),
                json.encodeToString(TileRoute.serializer(), oldKey),
            )
        assertEquals(oldKey, restoredKey)
        assertEquals(oldKey.hashCode(), restoredKey.hashCode())
        assertEquals(oldKey.toString(), restoredKey.toString())
        assertEquals(oldKey, oldKey)
        assertFalse(oldKey.equals(null))
        assertFalse(oldKey.equals(CollectionRoute))
        assertNotEquals(TileRoute("a"), restoredKey)
        val tile = mutableStateOf(restoredKey.tileId)
        var back = 0
        var ready = 0
        try {
            onMain { f.owner.foregroundEntry(deliberate = false) }
            content {
                MaterialTheme { TileRouteDestination(tile.value, f.owner, { back++ }, { ready++ }) }
            }
            compose.onNodeWithText("Tile closed").assertIsDisplayed()
            compose.onNodeWithText("Back to hosts").performClick()
            assertEquals(1, back)
            compose.runOnIdle {
                f.repo.writeFailure = java.io.IOException("Legacy focus disk full")
                tile.value = "a"
            }
            compose.onNodeWithText("Legacy focus disk full").assertIsDisplayed()
            assertEquals(0, ready)
            compose.runOnIdle {
                f.repo.writeFailure = null
                f.repo.gateOnWrite = f.repo.writes + 1
                f.repo.writeGate = CompletableDeferred()
                tile.value = "b"
            }
            compose.runOnIdle {
                assertEquals(0, ready)
                assertEquals(0, f.raw.openCalls)
                f.repo.writeGate!!.complete(Unit)
            }
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                ready == 1
            }
            compose.runOnIdle {
                assertEquals("b", f.repo.saved.focusedTileId)
                assertEquals(0, f.raw.openCalls)
            }
        } finally {
            compose.runOnIdle {
                f.repo.writeGate?.complete(Unit)
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun aSavedConnectionIsEditedFromConnectionsAndHostSessions() {
        // A saved connection's editor is reachable from Connections' host card menu and from the
        // host's sessions overflow menu, returning to the sessions screen after Save or Cancel.
        val f = SavedNavigationFixture(twoTileCollection())
        try {
            f.render()
            compose.waitUntil(2_000) { f.desktopShown }
            f.request(DesktopRequest.Connections)
            compose.onNodeWithText("Connections").assertIsDisplayed()
            compose.onNodeWithContentDescription("More options for Host").performClick()
            compose.onNodeWithText("Edit").performClick()
            compose.onNodeWithText("Edit host").assertIsDisplayed()
            compose.onNodeWithText("Name").assertTextContains("Host")
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Edit host").assertDoesNotExist()
            compose.onNodeWithText("Connections").assertIsDisplayed()

            // Editing from the host's sessions screen pushes EditHostRoute (without Delete); its
            // draft outlives recreation and Save returns cleanly with no leftover notice.
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithContentDescription("More options").performClick()
            compose.onNodeWithText("Edit host").performClick()
            compose.onNodeWithText("Delete").assertDoesNotExist()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Edit host").assertDoesNotExist()
            compose.onNodeWithText("session-42").assertIsDisplayed()

            compose.onNodeWithContentDescription("More options").performClick()
            compose.onNodeWithText("Edit host").performClick()
            compose.onNodeWithText("Name").performTextReplacement("Renamed")
            f.restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithText("Name").assertTextContains("Renamed")
            compose.onNodeWithText("Save").performClick()
            compose.onNodeWithText("Edit host").assertDoesNotExist()
            compose.onNodeWithText("Renamed").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(
                    "Renamed",
                    f.catalog.value.hosts.single { it.id == host().id }.displayName,
                )
                assertNull(
                    (f.hosts.state.value as com.tntmux.feature.hosts.HostsUiState.Ready).notice,
                )
            }

            // If the host is removed while its editor route is open, it shows unavailable and Back
            // steps cleanly back through Sessions and Connections into the reopened drawer.
            compose.onNodeWithContentDescription("More options").performClick()
            compose.onNodeWithText("Edit host").performClick()
            compose.runOnIdle { f.catalog.value = HostCatalog() }
            compose.onNodeWithText("Host unavailable").assertIsDisplayed()
            compose.onNodeWithText("Back").performClick()
            compose.onNodeWithText("Host unavailable").assertIsDisplayed()
            f.back()
            compose.onNodeWithText("Connections").assertIsDisplayed()
            assertEquals(0, f.drawerReopens)
            f.back()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            assertEquals(1, f.drawerReopens)
        } finally {
            f.close()
        }
    }

    @Test
    fun settingsSshKeysOpenTheAppsKeysAndStepBackThroughSettingsToDrawer() {
        // Drawer Settings -> SSH keys -> Back -> Settings -> Back -> reopen drawer.
        val f = SavedNavigationFixture(twoTileCollection())
        try {
            f.render()
            compose.waitUntil(2_000) { f.desktopShown }
            f.request(DesktopRequest.Settings)
            compose.onNodeWithText("Settings").assertIsDisplayed()
            compose.onNodeWithText("Manage keys").performScrollTo().performClick()
            compose.onNodeWithText("SSH keys").assertIsDisplayed()
            compose.runOnIdle { assertFalse(f.desktopShown) }
            compose.onNodeWithText("No SSH keys imported yet.").assertIsDisplayed()
            // The fixture's device key can't be made.
            compose.onNodeWithText("Copy key-install command").performClick()
            compose.waitUntil(2_000) {
                compose
                    .onAllNodesWithText("Device key is unavailable")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithText("Back").performClick()
            compose.onNodeWithText("Settings").assertIsDisplayed()
            assertEquals(0, f.drawerReopens)
            compose.onNodeWithText("Back").performClick()
            compose.waitUntil(2_000) { f.desktopShown }
            assertEquals(1, f.drawerReopens)
        } finally {
            f.close()
        }
    }

    @Test
    fun sessionListRouteOffersTheTailscaleSignInWhileItsListingIsHeld() {
        val link = "https://login.tailscale.com/a/held"
        val routes = SavedNavigationFixture(twoTileCollection().copy(autoResume = false))
        val listing = CompletableDeferred<List<SessionSummary>>()
        try {
            routes.render(SessionService { listing.await() })
            compose.runOnIdle { routes.raw.signIns.value = mapOf(host().signInHost to link) }
            // A tile's Choose session, as its menu asks for it.
            routes.request(DesktopRequest.ChooseSession(routes.repo.saved.tiles.first()))
            compose.onNodeWithContentDescription("Loading sessions").assertIsDisplayed()
            compose.onNodeWithText(activity.get().resources.signInMessage(link)).assertIsDisplayed()
            compose.onNodeWithText("Sign in").performClick()
            compose.runOnIdle {
                val opened = shadowOf(activity.get()).nextStartedActivity
                assertEquals(Intent.ACTION_VIEW, opened.action)
                assertEquals(link, opened.dataString)
                routes.raw.signIns.value = emptyMap()
            }
            compose.onNodeWithText("Sign in").assertDoesNotExist()
            compose.onNodeWithContentDescription("Loading sessions").assertIsDisplayed()
            compose.runOnIdle { listing.complete(emptyList()) }
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            routes.close()
        }
    }

    @Test
    fun leavingASessionListRouteClearsItsViewModel() {
        // The route's entry owns its ViewModel, so going back clears it and cancels its listing.
        val routes = SavedNavigationFixture(twoTileCollection().copy(autoResume = false))
        var cancelled = false
        try {
            routes.render(
                SessionService {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled = true
                    }
                },
            )
            routes.request(DesktopRequest.ChooseSession(routes.repo.saved.tiles.first()))
            compose.onNodeWithContentDescription("Loading sessions").assertIsDisplayed()
            compose.runOnIdle {
                assertFalse(cancelled)
                activity.get().onBackPressedDispatcher.onBackPressed()
            }
            // Idle only once the route's exit transition ends and its entry leaves the composition.
            compose.runOnIdle {
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(routes.desktopShown)
                assertTrue(cancelled)
            }
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            routes.close()
        }
    }

    @Test
    fun aSessionListRouteKeepsItsViewModelThroughRecreation() {
        // A recreated route finds its entry's ViewModel, and the listing it started, still there.
        val routes = SavedNavigationFixture(twoTileCollection().copy(autoResume = false))
        val listing = CompletableDeferred<List<SessionSummary>>()
        var listings = 0
        try {
            routes.render(
                SessionService {
                    listings++
                    listing.await()
                },
            )
            routes.request(DesktopRequest.ChooseSession(routes.repo.saved.tiles.first()))
            compose.onNodeWithContentDescription("Loading sessions").assertIsDisplayed()
            routes.restoration.emulateSavedInstanceStateRestore()
            compose.runOnIdle { listing.complete(listOf(session().copy(displayName = "kept"))) }
            compose.onNodeWithText("kept").assertIsDisplayed()
            compose.runOnIdle { assertEquals(1, listings) }
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            routes.close()
        }
    }

    @Test
    fun pickerAndSessionListOfferTheTailscaleSignInWhileAHostListingIsHeld() {
        val f = SavedNavigationFixture(desktopCollection().copy(autoResume = false))
        var held = CompletableDeferred<List<SessionSummary>>()
        val link = "https://login.tailscale.com/a/held"
        fun opened(): String =
            shadowOf(activity.get())
                .nextStartedActivity
                .also { assertEquals(Intent.ACTION_VIEW, it.action) }
                .dataString!!
        try {
            onMain { f.catalog.value = HostCatalog(hosts = listOf(host())) }
            f.render(SessionService { held.await() })
            f.request(DesktopRequest.Connections)
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithContentDescription("Loading sessions").assertExists()
            compose.onNodeWithText("Sign in").assertDoesNotExist()
            // Another address's held login is not this host's.
            compose.runOnIdle {
                f.raw.signIns.value = mapOf(host().copy(port = 22).signInHost to link)
            }
            compose.onNodeWithText("Sign in").assertDoesNotExist()
            compose.runOnIdle { f.raw.signIns.value = mapOf(host().signInHost to link) }
            compose.onNodeWithText(activity.get().resources.signInMessage(link)).assertIsDisplayed()
            compose.onNodeWithText("Sign in").performClick()
            compose.runOnIdle { assertEquals(link, opened()) }
            // Signing in ends the wait first; then the same listing completes.
            compose.runOnIdle { f.raw.signIns.value = emptyMap() }
            compose.onNodeWithText("Sign in").assertDoesNotExist()
            compose.onNodeWithContentDescription("Loading sessions").assertExists()
            compose.runOnIdle { held.complete(emptyList()) }
            compose.waitUntil(2_000) {
                compose.onAllNodesWithText("No tmux sessions").fetchSemanticsNodes().isNotEmpty()
            }
            // A refresh that has to reconnect can be held too, with the list still shown.
            compose.runOnIdle { held = CompletableDeferred() }
            compose.onNodeWithText("Refresh").performClick()
            compose.onNodeWithText("Refresh").assertIsNotEnabled()
            compose.onNodeWithText("Sign in").assertDoesNotExist()
            compose.runOnIdle { f.raw.signIns.value = mapOf(host().signInHost to link) }
            compose.onNodeWithText("Sign in").performClick()
            compose.runOnIdle {
                assertEquals(link, opened())
                f.raw.signIns.value = emptyMap()
                held.complete(emptyList())
            }
            compose.onNodeWithText("Sign in").assertDoesNotExist()
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            f.close()
        }
        // A held refresh there keeps the list and adds the prompt above it, visible even
        // when a long list is scrolled to its first session.
        val many = (1uL..30uL).map { SessionSummary(it, "session-$it", 1u, 0u, "today") }
        val state =
            mutableStateOf<SessionListUiState>(
                SessionListUiState.Content(alpha, many, refreshing = true),
            )
        val signIn = mutableStateOf<String?>(null)
        content {
            MaterialTheme {
                SessionListScreen(
                    alpha,
                    state.value,
                    {},
                    {},
                    {},
                    {},
                    signIn = signIn.value,
                    trustUi = AppHostTrustUi,
                )
            }
        }
        compose.onNodeWithText("Sign in").assertDoesNotExist()
        compose.onNodeWithText("session-1").assertIsDisplayed()
        compose.runOnIdle { signIn.value = link }
        compose.onNodeWithText(activity.get().resources.signInMessage(link)).assertIsDisplayed()
        compose.onNodeWithText("Sign in").assertIsDisplayed().performClick()
        compose.onNodeWithText("session-1").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(link, opened())
            state.value = SessionListUiState.Content(alpha, many)
        }
        compose.onNodeWithText("Sign in").assertDoesNotExist()
    }

    @Test
    fun tilePickerAddsNamedWindowsRevealsTiledOnesAndCreatesTargetsByName() {
        val saved =
            desktopCollection()
                .copy(
                    autoResume = false,
                    tiles = desktopCollection().tiles.take(1),
                    viewport = DesktopViewport(-900f, 0f, 1f),
                )
        fun window(screen: SessionSnapshot, id: ULong) =
            screen.windows
                .single()
                .copy(
                    id = id,
                    name = "w$id",
                    active = id == 12uL,
                    panes = screen.windows.single().panes.map { it.copy(id = id + 100uL) },
                )
        // A created session has its own window; session 42 gains listed and created windows.
        val f =
            SavedNavigationFixture(
                saved,
                transformSnapshot = { screen ->
                    screen.copy(
                        windows =
                            if (screen.sessionId >= 44uL)
                                listOf(window(screen, screen.sessionId - 32uL))
                            else screen.windows + listOf(5uL, 9uL).map { window(screen, it) },
                    )
                },
            )
        val targets = PickerTargets()
        val main =
            session()
                .copy(
                    displayName = "main",
                    name = "main",
                    windowList =
                        WindowList(
                            listOf(
                                WindowSummary(2u, 0u, "editor", true, "editor"),
                                WindowSummary(5u, 1u, "logs", false, "logs"),
                                WindowSummary(9u, 2u, "api", false, "api"),
                            ),
                        ),
                )
        var revealed = 0
        try {
            f.render(
                SessionService { listOf(main, session(43u).copy(displayName = "spare")) },
                targets,
            ) {
                revealed++
            }
            f.request(DesktopRequest.Connections)
            compose.onNodeWithText("Connections").assertIsDisplayed()
            compose.onNodeWithText("1 open").assertIsDisplayed()
            // Tapping a host opens its sessions with inline windows.
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithText("main").assertIsDisplayed()
            compose.onNodeWithText("Open").assertIsDisplayed()
            compose.onNodeWithText("No tmux sessions").assertDoesNotExist()
            // An already-tiled window is revealed: no attach, no save, just Locate.
            compose.onNodeWithTag("Pick window 2").performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown && f.owner.reveal.value == "a"
            }
            compose.runOnIdle { assertEquals(1, revealed) }
            compose.runOnIdle {
                f.owner.revealHandled("a")
            } // As the desktop does when it locates the tile.
            compose.runOnIdle {
                assertEquals(0, f.raw.openCalls)
                assertEquals(listOf("a"), f.repo.saved.tiles.map { it.id })
            }
            // A listed window of an unattached session opens by its name.
            f.request(DesktopRequest.Connections)
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithText("Current window").assertDoesNotExist()
            compose.onNodeWithTag("Pick window 5").performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.repo.saved.tiles.size == 2
            }
            compose.runOnIdle {
                val logs = f.repo.saved.tiles.last()
                assertEquals(
                    Triple(5uL, "logs", "main"),
                    Triple(logs.windowId, logs.windowName, logs.sessionName),
                )
                assertEquals(logs.id, f.repo.saved.focusedTileId)
            }
            // Creation: names tmux would rewrite are explained before anything runs.
            f.request(DesktopRequest.Connections)
            compose.onNodeWithText("2 open").assertIsDisplayed()
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            // With notifications off, an open workspace's routes offer to turn them on.
            compose.runOnIdle {
                assertNotEquals(WorkspacePhase.IDLE, f.workspace.state.value.phase)
                f.notificationsGranted.value = false
            }
            compose
                .onNodeWithText("Notifications are off. Tap here to turn them on.")
                .performClick()
            compose.runOnIdle {
                assertEquals(1, f.notificationTaps)
                f.notificationsGranted.value = true
            }
            compose
                .onNodeWithText("Notifications are off. Tap here to turn them on.")
                .assertDoesNotExist()
            compose.onAllNodesWithText("+ New window").onFirst().performClick()
            compose.onNodeWithText("Window name (optional)").performTextInput(" api")
            compose.onNodeWithText("Remove leading or trailing spaces.").assertIsDisplayed()
            compose.onNodeWithText("Create window").assertIsNotEnabled()
            compose.onNodeWithText("Window name (optional)").performTextReplacement("api")
            compose.runOnIdle { targets.gate = CompletableDeferred() }
            compose.onNodeWithText("Create window").performClick()
            compose.onNodeWithContentDescription("Opening tile").assertExists()
            compose.onNodeWithText("Create window").assertIsNotEnabled()
            compose.onNodeWithTag("Pick window 5").assertIsNotEnabled()
            compose.runOnIdle {
                targets.gate!!.complete(Unit)
                targets.gate = null
            }
            // The attached session's checked live catalog admits the created window.
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.repo.saved.tiles.size == 3
            }
            compose.runOnIdle {
                assertEquals(9uL, f.repo.saved.tiles.last().windowId)
                assertEquals(listOf("window:42:api"), targets.calls)
            }
            f.request(DesktopRequest.Connections)
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithText("+ New session…").performClick()
            compose.onNodeWithText("Session name").performTextInput("main")
            compose.onNodeWithText("A session with that name already exists.").assertIsDisplayed()
            compose.onNodeWithText("Create session").assertIsNotEnabled()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("+ New session…").performClick()
            compose.onNodeWithText("Session name").performTextInput("fresh")
            compose.runOnIdle { targets.failure = SessionListFailure(SessionFailureKind.PROTOCOL) }
            compose.onNodeWithText("Create session").performClick()
            compose.onNodeWithText(SessionFailureKind.PROTOCOL.userMessage()).assertIsDisplayed()
            compose.onNodeWithText("Dismiss").performClick()
            compose.onNodeWithText(SessionFailureKind.PROTOCOL.userMessage()).assertDoesNotExist()
            compose.runOnIdle { targets.failure = null }
            compose.onNodeWithText("Create session").performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.repo.saved.tiles.size == 4
            }
            compose.runOnIdle {
                assertEquals(
                    listOf("window:42:api", "session:fresh", "session:fresh"),
                    targets.calls,
                )
                assertEquals(
                    Triple(44uL, 12uL, "fresh"),
                    f.repo.saved.tiles.last().let {
                        Triple(it.sessionId, it.windowId, it.sessionName)
                    },
                )
            }
            // The app-owned picker keeps a pending create across leaving and re-entering the host's
            // sessions screen, and its completion returns the user to the desktop.
            f.request(DesktopRequest.Connections)
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithText("+ New session…").performClick()
            compose.onNodeWithText("Session name").performTextInput("again")
            compose.runOnIdle { targets.gate = CompletableDeferred() }
            compose.onNodeWithText("Create session").performClick()
            compose.onNodeWithContentDescription("Back to hosts").performClick()
            compose.onNodeWithText("Connections").assertIsDisplayed()
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithContentDescription("Opening tile").assertExists()
            compose.onNodeWithText("+ New session…").assertIsNotEnabled()
            compose.runOnIdle {
                targets.gate!!.complete(Unit)
                targets.gate = null
            }
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.repo.saved.tiles.last().sessionName == "again"
            }
            compose.runOnIdle { assertTrue(f.desktopShown) }
            // Leaving the sessions route while creation runs keeps the user on Connections; the
            // tile is still revealed later.
            f.request(DesktopRequest.Connections)
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithText("+ New session…").performClick()
            compose.onNodeWithText("Session name").performTextInput("later")
            compose.runOnIdle { targets.gate = CompletableDeferred() }
            compose.onNodeWithText("Create session").performClick()
            compose.onNodeWithContentDescription("Back to hosts").performClick()
            compose.runOnIdle {
                targets.gate!!.complete(Unit)
                targets.gate = null
                shadowOf(Looper.getMainLooper()).idle()
            }
            compose.onNodeWithText("Connections").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals("later", f.repo.saved.tiles.last().sessionName)
                assertEquals(f.repo.saved.tiles.last().id, f.owner.reveal.value)
            }
            compose.runOnIdle { activity.get().onBackPressedDispatcher.onBackPressed() }
            // Back schedules a Compose transition; draining Android's looper alone does not drive
            // its frame clock.
            compose.waitForIdle()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            compose.runOnIdle {
                f.repo.saved.tiles.last().id.let {
                    assertEquals(it, f.owner.reveal.value)
                    f.owner.revealHandled(it)
                }
            }
            // Add host draft outlives a recreated activity, all of it but the password, and a
            // canceled editor stays closed across recreation and covering routes.
            f.request(DesktopRequest.Connections)
            compose.onNodeWithText("Add host").performClick()
            compose.onNodeWithText("Name").performTextReplacement("Work")
            compose.onNodeWithText("Host or MagicDNS name").performTextReplacement("work.tail")
            compose.onNodeWithText("SSH user").performTextReplacement("alice")
            compose
                .onNodeWithText("Password (device key tried first)")
                .performScrollTo()
                .performClick()
            compose
                .onNodeWithText("SSH password")
                .performScrollTo()
                .performTextReplacement("hunter2")
            f.restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithText("Name").assertTextContains("Work")
            compose.onNodeWithText("Host or MagicDNS name").assertTextContains("work.tail")
            compose.onNodeWithText("SSH user").assertTextContains("alice")
            // Its sign-in choice is back with an empty password field: the password is never saved
            // outside its store.
            compose
                .onNode(hasSetTextAction() and hasText("SSH password"))
                .performScrollTo()
                .assert(
                    SemanticsMatcher.expectValue(
                        androidx.compose.ui.semantics.SemanticsProperties.EditableText,
                        androidx.compose.ui.text.AnnotatedString(""),
                    ),
                )
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Host or MagicDNS name").assertDoesNotExist()
            // A closed editor stays closed through a recreation and across a covering route too.
            f.restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithText("Connections").assertIsDisplayed()
            compose.onNodeWithText("Host or MagicDNS name").assertDoesNotExist()
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithContentDescription("Back to hosts").performClick()
            compose.onNodeWithText("Connections").assertIsDisplayed()
            compose.onNodeWithText("Host or MagicDNS name").assertDoesNotExist()
            // A session opened directly from a host's Sessions screen is located on the desktop.
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithText("spare").performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            compose.runOnIdle {
                f.repo.saved.let { saved ->
                    assertEquals(
                        43uL,
                        saved.tiles.single { it.id == saved.focusedTileId }.sessionId,
                    )
                    assertEquals(saved.focusedTileId, f.owner.reveal.value)
                }
            }
        } finally {
            f.close()
        }
    }

    @Test
    fun tilePickerHostTrustFailureAndEmptyStatesRemainRecoverable() {
        val f = SavedNavigationFixture(desktopCollection().copy(autoResume = false))
        var listing: () -> List<SessionSummary> = {
            throw SessionListFailure(SessionFailureKind.CONNECTION)
        }
        val hardFail =
            SessionTrustHardFail(
                "host",
                22u,
                "ssh-ed25519",
                listOf("SHA256:old"),
                "SHA256:new",
                revoked = false,
            )
        try {
            onMain { f.catalog.value = HostCatalog(hosts = listOf(host(), beta)) }
            f.render(SessionService { listing() })
            f.request(DesktopRequest.Connections)
            compose.onNodeWithText("Connections").assertIsDisplayed()
            // Connections lists hosts only; sessions load only when a host is opened.
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithText(SessionFailureKind.CONNECTION.userMessage()).assertIsDisplayed()
            compose.onNodeWithText("Edit host").assertIsDisplayed()
            listing = { throw SessionTrustRequired(firstContact()) }
            compose.onNodeWithText("Retry").performClick()
            compose.onNodeWithText("First connection").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            listing = { throw hardFail }
            compose.onNodeWithText("Retry").performClick()
            compose.onNodeWithText("Host key settings").assertIsDisplayed()
            listing = { emptyList() }
            compose.onNodeWithText("Host key settings").performClick()
            compose
                .onNodeWithText("${host().displayName} · ${host().address}:${host().port}")
                .assertExists()
            compose.runOnIdle { activity.get().onBackPressedDispatcher.onBackPressed() }
            // Returning from Host keys re-checks a hard-failed session list and offers + New
            // session… on an empty host.
            compose.onNodeWithText("No tmux sessions").assertIsDisplayed()
            compose.onNodeWithText("+ New session…").assertIsDisplayed()
            // An untiled session's active window is marked Current window.
            listing = {
                listOf(
                    session(43u)
                        .copy(
                            windowList =
                                WindowList(listOf(WindowSummary(9u, 0u, "shell", true, "shell"))),
                        ),
                )
            }
            compose.onNodeWithText("Refresh").performClick()
            compose.onNodeWithText("Current window").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back to hosts").performClick()
            compose.onNodeWithText("Connections").assertIsDisplayed()
            // Revoked host key on another host stays recoverable too.
            listing = { throw hardFail.copy(revoked = true) }
            compose.onNodeWithContentDescription("Open sessions for Beta").performClick()
            compose.onNodeWithText("Host key settings").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back to hosts").performClick()
            compose.runOnIdle { f.catalog.value = HostCatalog() }
            compose.onNodeWithText("No hosts yet").assertIsDisplayed()
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            f.close()
        }
    }

    @Test
    fun aTilesSessionIsChosenAgainWithAWindowOnItsHostOrAnother() {
        // The desktop's Choose session (`DesktopRequest.ChooseSession`): the tile's host lists its
        // sessions, a live session asks which of its windows, another host is a step away, and a
        // failed write keeps the old binding.
        val f =
            SavedNavigationFixture(
                desktopCollection(),
                transformSnapshot = { screen ->
                    screen.copy(
                        windows =
                            (2uL..20uL).map { id ->
                                screen.windows
                                    .single()
                                    .copy(
                                        id = id,
                                        name = "window $id",
                                        active = id == 3uL,
                                        panes =
                                            screen.windows.single().panes.map {
                                                it.copy(id = id + 100uL)
                                            },
                                    )
                            },
                    )
                },
                presented = true,
            )
        var hardFail = false
        fun tile(id: String) = f.repo.saved.tiles.first { it.id == id }
        try {
            f.render(
                SessionService { host ->
                    if (hardFail)
                        throw SessionTrustHardFail(
                            "host",
                            22u,
                            "ssh-ed25519",
                            listOf("SHA256:old"),
                            "SHA256:new",
                            revoked = false,
                        )
                    listOf(if (host.id == beta.id) session() else session(43u))
                },
            )
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.owner.controller("b")?.state?.value is TerminalUiState.Live
            }
            // The reconnect sheet's Another host…: the hosts first, then the chosen one's sessions
            // with live windows shown inline.
            f.request(DesktopRequest.ChooseHost(tile("b")))
            compose.onNodeWithText("Choose host").assertIsDisplayed()
            compose.onNodeWithContentDescription("Open sessions for Beta").assertIsDisplayed()
            compose
                .onNodeWithContentDescription("Open sessions for ${host().displayName}")
                .performClick()
            compose.onNodeWithTag("Pick window 20").performScrollTo().performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown && tile("b").windowId == 20uL
            }
            // Another host, after a failed write that changes nothing and attaches nothing.
            f.request(DesktopRequest.ChooseSession(tile("b")))
            compose.onNodeWithContentDescription("More options").performClick()
            compose.onNodeWithText("Choose another host").performClick()
            compose.onNodeWithContentDescription("Open sessions for Beta").performClick()
            val before = f.repo.saved
            val opens = f.raw.openCalls
            compose.runOnIdle {
                f.repo.writeFailure = IllegalStateException("Collection write failed")
            }
            compose.onAllNodesWithText("session").onFirst().performClick()
            compose.onNodeWithText("Collection write failed").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(before, f.repo.saved)
                assertEquals(opens, f.raw.openCalls)
                f.repo.writeFailure = null
            }
            compose.onAllNodesWithText("session").onFirst().performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown && tile("b").hostId == beta.id
            }
            // A host key that no longer matches offers Back and its host's key settings.
            compose.runOnIdle { hardFail = true }
            f.request(DesktopRequest.ChooseSession(tile("a")))
            compose.onNodeWithText("Host key settings").assertIsDisplayed()
            // The hard failure's own Back, not the list's `Back to hosts`.
            compose
                .onNode(hasText("Back") and !hasContentDescription("Back to hosts"))
                .performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            f.request(DesktopRequest.ChooseSession(tile("a")))
            compose.onNodeWithText("Host key settings").performClick()
            compose
                .onNodeWithText("${host().displayName} · ${host().address}:${host().port}")
                .assertExists()
            // A tile whose host is gone chooses a host first; a host removed under its route says
            // so.
            compose.runOnIdle {
                hardFail = false
                f.catalog.value = HostCatalog(hosts = listOf(beta))
            }
            f.request(DesktopRequest.ChooseSession(tile("a")))
            compose.onNodeWithContentDescription("Open sessions for Beta").assertIsDisplayed()
            compose.onNodeWithContentDescription("More options for Beta").performClick()
            compose.onNodeWithText("Host keys").performClick()
            compose.onNodeWithText("Beta · beta.tail:2222").assertExists()
            compose.runOnIdle { f.catalog.value = HostCatalog(hosts = listOf(host())) }
            compose.onNodeWithText("Host unavailable").assertIsDisplayed()
            f.request(DesktopRequest.ChooseSession(tile("a")))
            compose.onAllNodesWithText("session").onFirst().assertIsDisplayed()
            compose.runOnIdle { f.catalog.value = HostCatalog(hosts = listOf(beta)) }
            compose.onNodeWithText("Host unavailable").assertIsDisplayed()
            compose.onNodeWithText("Choose another host").performClick()
            compose.onNodeWithContentDescription("Open sessions for Beta").assertIsDisplayed()
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            f.close()
        }
    }

    @Test
    fun backStepsThroughConnectionsAndReopensDrawerAcrossRecreation() {
        val f = SavedNavigationFixture(twoTileCollection())
        try {
            f.render()
            compose.waitUntil(2_000) { f.desktopShown }
            f.request(DesktopRequest.Connections)
            compose.onNodeWithText("Connections").assertIsDisplayed()
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithText("session-42").assertIsDisplayed()
            compose.onNodeWithContentDescription("More options").performClick()
            compose.onNodeWithText("Host keys").performClick()
            compose.onNodeWithText("Host key settings").assertIsDisplayed()

            // Back stack and drawer-origin return state survive Activity recreation.
            f.restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithText("Host key settings").assertIsDisplayed()

            f.back()
            compose.onNodeWithText("session-42").assertIsDisplayed()
            assertEquals(0, f.drawerReopens)

            f.back()
            compose.onNodeWithText("Connections").assertIsDisplayed()
            assertEquals(0, f.drawerReopens)

            f.back()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            assertEquals(1, f.drawerReopens)
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            f.close()
        }
    }

    @Test
    fun backStepsThroughSettingsEditorsAboutDocumentsAndReopensDrawerAcrossRecreation() {
        val f = SavedNavigationFixture(twoTileCollection())
        try {
            f.render()
            compose.waitUntil(2_000) { f.desktopShown }
            f.request(DesktopRequest.Settings)
            compose.onNodeWithText("Settings").assertIsDisplayed()

            // Extra-keys editor dialog dismisses back to Settings.
            compose.onNodeWithText("Extra keys").performScrollTo().performClick()
            compose.onNodeWithText("Reset to defaults").assertExists()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Reset to defaults").assertDoesNotExist()
            compose.onNodeWithText("Settings").assertIsDisplayed()

            // Keyboard-shortcuts editor dialog survives recreation and dismisses back to Settings.
            compose.onNodeWithText("Keyboard shortcuts").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Set shortcut: Next tile").assertExists()
            f.restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithContentDescription("Set shortcut: Next tile").assertExists()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithContentDescription("Set shortcut: Next tile").assertDoesNotExist()

            // Settings -> Support survives recreation and steps back to Settings.
            compose.onNodeWithText("Diagnostics and bug reports").performScrollTo().performClick()
            compose.onNodeWithText("Copy diagnostics").assertIsDisplayed()
            f.restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithText("Copy diagnostics").assertIsDisplayed()
            f.back()
            compose.onNodeWithText("Settings").assertIsDisplayed()
            assertEquals(0, f.drawerReopens)

            // Settings -> About -> MIT License survives recreation and steps back one level at a
            // time through the drawer.
            compose.onNodeWithText("About TNTmux").performScrollTo().performClick()
            compose.onNodeWithText("MIT License").performScrollTo().performClick()
            compose
                .onNodeWithText("Permission is hereby granted", substring = true)
                .assertIsDisplayed()
            f.restoration.emulateSavedInstanceStateRestore()
            compose
                .onNodeWithText("Permission is hereby granted", substring = true)
                .assertIsDisplayed()

            f.back()
            compose.onNodeWithText("About").assertIsDisplayed()
            assertEquals(0, f.drawerReopens)

            f.back()
            compose.onNodeWithText("Settings").assertIsDisplayed()
            assertEquals(0, f.drawerReopens)

            f.back()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            assertEquals(1, f.drawerReopens)
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            f.close()
        }
    }

    @Test
    fun doneNotificationAndTileOpenReturnToBareDesktopWithoutReopeningDrawer() {
        val f = SavedNavigationFixture(twoTileCollection())
        try {
            f.render()
            compose.waitUntil(2_000) { f.desktopShown }

            // Done from nested About document jumps straight to the bare desktop.
            f.request(DesktopRequest.Settings)
            compose.onNodeWithText("About TNTmux").performScrollTo().performClick()
            compose.onNodeWithText("MIT License").performScrollTo().performClick()
            compose.onNodeWithText("Done").performClick()
            compose.waitUntil(2_000) { f.desktopShown }
            assertEquals(0, f.drawerReopens)

            // Done from Sessions jumps straight to the bare desktop.
            f.request(DesktopRequest.Connections)
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithText("session-42").assertIsDisplayed()
            compose.onNodeWithText("Done").performClick()
            compose.waitUntil(2_000) { f.desktopShown }
            assertEquals(0, f.drawerReopens)

            // Notification tap returns to the bare desktop without reopening the drawer.
            f.request(DesktopRequest.Settings)
            compose.onNodeWithText("Settings").assertIsDisplayed()
            compose.runOnIdle { f.notificationOpenRequest.intValue++ }
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            assertEquals(0, f.drawerReopens)

            // Picking a session opens the tile and returns to the bare desktop.
            f.request(DesktopRequest.Connections)
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithText("session-43").performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            assertEquals(0, f.drawerReopens)
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            f.close()
        }
    }

    @Test
    fun tileOriginFlowsStepBackToBareDesktopWithoutReopeningDrawer() {
        val f = SavedNavigationFixture(twoTileCollection())
        try {
            f.render()
            compose.waitUntil(2_000) { f.desktopShown }

            // Reconnect sheet -> Another host -> Sessions -> Host keys steps back to desktop.
            val tile = f.repo.saved.tiles.first()
            f.request(DesktopRequest.ChooseHost(tile))
            compose.onNodeWithText("Choose host").assertIsDisplayed()
            compose.onNodeWithContentDescription("Open sessions for Host").performClick()
            compose.onNodeWithText("session-42").assertIsDisplayed()
            compose.onNodeWithContentDescription("More options").performClick()
            compose.onNodeWithText("Host keys").performClick()
            compose.onNodeWithText("Host key settings").assertIsDisplayed()

            f.back()
            compose.onNodeWithText("session-42").assertIsDisplayed()
            f.back()
            compose.onNodeWithText("Choose host").assertIsDisplayed()
            f.back()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            assertEquals(0, f.drawerReopens)

            // Tile hard-fail -> Host keys steps straight back to bare desktop.
            f.request(DesktopRequest.HostSettings(host().id))
            compose.onNodeWithText("Host key settings").assertIsDisplayed()
            f.back()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            assertEquals(0, f.drawerReopens)

            // Tile Choose session (both with host present and with host removed) steps back to
            // the bare desktop without reopening the drawer.
            f.request(DesktopRequest.ChooseSession(tile))
            compose.onNodeWithText("session-42").assertIsDisplayed()
            f.back()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            assertEquals(0, f.drawerReopens)

            compose.runOnIdle { f.catalog.value = HostCatalog() }
            f.request(DesktopRequest.ChooseSession(tile))
            compose.onNodeWithText("Choose host").assertIsDisplayed()
            f.back()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            assertEquals(0, f.drawerReopens)
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            f.close()
        }
    }
}
