package com.tntmux.feature.desktop

import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertAll
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.dp
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.TmuxClientService
import com.tntmux.core.connections.toCore
import com.tntmux.core.data.HostRepository
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.testing.CollectionFakeRepository
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.testing.FakeConnection
import com.tntmux.core.testing.FakePreferencesRepository
import com.tntmux.core.testing.FakeTerminalEngine
import com.tntmux.core.testing.FakeTerminalService
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.navigationCollection
import com.tntmux.core.testing.snapshot
import com.tntmux.core.testing.termlibController
import com.tntmux.core.testing.testWorkspace
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.core.ui.DrawerIcons
import com.tntmux.core.workspace.CollectionCoordinator
import com.tntmux.core.workspace.ExitBarrier
import com.tntmux.core.workspace.NavigationKind
import com.tntmux.core.workspace.NavigationRequest
import com.tntmux.core.workspace.TerminalConnection
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalEngineFactory
import com.tntmux.core.workspace.TerminalListener
import com.tntmux.core.workspace.TerminalService
import com.tntmux.core.workspace.TileReconnector
import com.tntmux.core.workspace.WorkspaceCoordinator
import com.tntmux.core.workspace.WorkspacePhase
import com.tntmux.core.workspace.navigationRequest
import com.tntmux.core.workspace.toCore
import com.tntmux.programs.Programs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class WorkspaceDrawerTest : DesktopComposeHostTest() {
    @Test
    fun collectionLoadFailureAndFailedExitRetainExplicitRetryControls() {
        val tasks = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val hosts = collectionHosts(MutableStateFlow(HostCatalog()))
        val repo = CollectionFakeRepository().apply { loadGate = CompletableDeferred() }
        val exits = ExitBarrier()
        lateinit var workspace: WorkspaceCoordinator
        workspace =
            testWorkspace(
                FakeTerminalService(),
                tasks,
                { workspace.serviceStarted(it) },
                exitBarrier = exits,
                createController = ::termlibController,
            )
        val owner =
            CollectionCoordinator(
                repo,
                FakePreferencesRepository(),
                hosts,
                workspace,
                tasks,
                exits,
                clients = noClients,
                sessions = noSessions,
            )
        val replacementRepo =
            CollectionFakeRepository().apply {
                loadFailure = java.io.IOException("replacement unreadable")
                writeFailure = java.io.IOException("replacement unwritable")
            }
        val replacementExits = ExitBarrier()
        lateinit var replacementWorkspace: WorkspaceCoordinator
        replacementWorkspace =
            testWorkspace(
                FakeTerminalService(),
                tasks,
                { replacementWorkspace.serviceStarted(it) },
                exitBarrier = replacementExits,
                createController = ::termlibController,
            )
        val replacement =
            CollectionCoordinator(
                replacementRepo,
                FakePreferencesRepository(),
                hosts,
                replacementWorkspace,
                tasks,
                replacementExits,
                clients = noClients,
                sessions = noSessions,
            )
        val selectedOwner = mutableStateOf(owner)
        val popups = testDesktopPopups().apply { drawer.open = true }
        val reconnector = TileReconnector(owner, noSessions, NoTargets, tasks)
        try {
            onMain { owner.foregroundEntry() }
            content {
                MaterialTheme {
                    Box(Modifier.size(411.dp, 891.dp)) {
                        DesktopPopupsContent(
                            owner = selectedOwner.value,
                            popups = popups,
                            host = noopDrawerHost,
                            routes = noopDesktopRoutes,
                            selection = noopSelectionHost,
                            edits = noopPaneEdits,
                            reconnector = reconnector,
                            panels = desktopTestPanels,
                        )
                    }
                }
            }
            compose.onNodeWithText("Loading workspace…").assertIsDisplayed()
            compose.onNodeWithText("Retry loading workspace").assertIsNotEnabled()
            compose.runOnIdle {
                repo.loadFailure = java.io.IOException("unreadable")
                repo.loadGate!!.complete(Unit)
            }
            compose.onNodeWithText("Workspace could not be loaded. Retry.").assertIsDisplayed()
            compose.onNodeWithText("Retry loading workspace").performClick()
            compose.runOnIdle {
                repo.writeFailure = java.io.IOException("unwritable")
                owner.exit()
                shadowOf(Looper.getMainLooper()).idle()
            }
            compose.onNodeWithText("Retry Exit").performClick()
            val oldReads = repo.loads
            val oldWrites = repo.writes
            compose.runOnIdle {
                replacement.foregroundEntry()
                replacement.exit()
                selectedOwner.value = replacement
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(replacement.state.value.saved)
            }
            val replacementReads = replacementRepo.loads
            val replacementWrites = replacementRepo.writes
            compose.onNodeWithText("Retry loading workspace").performClick()
            compose.onNodeWithText("Retry Exit").performClick()
            compose.runOnIdle {
                assertEquals(replacementReads + 1, replacementRepo.loads)
                assertEquals(replacementWrites + 1, replacementRepo.writes)
                assertEquals(oldReads, repo.loads)
                assertEquals(oldWrites, repo.writes)
                replacementRepo.loadFailure = null
                replacementRepo.writeFailure = null
            }
            compose.onNodeWithText("Retry Exit").performClick()
            compose.onNodeWithText("Exited — Resume to reconnect").assertIsDisplayed()
            compose.runOnIdle {
                assertFalse(replacement.state.value.exiting)
                assertFalse(replacementRepo.saved.autoResume)
                assertTrue(owner.state.value.exiting)
                assertEquals(oldReads, repo.loads)
                assertEquals(oldWrites, repo.writes)
                selectedOwner.value = owner
            }
            compose.runOnIdle {
                repo.loadFailure = null
                repo.writeFailure = null
                shadowOf(Looper.getMainLooper()).idle()
            }
            compose.onNodeWithText("Retry Exit").performClick()
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            compose.onNodeWithText("Exited — Resume to reconnect").assertIsDisplayed()
            compose.onNodeWithText("Tap a tile to act on it").assertIsDisplayed()
            compose.runOnIdle { assertEquals(WorkspacePhase.IDLE, workspace.state.value.phase) }
        } finally {
            tasks.cancel()
        }
    }

    @Test
    fun collectionAttentionPendingAndDrainingStatusesDoNotClaimExitCompletedEarly() {
        val tasks = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val catalog = MutableStateFlow(HostCatalog())
        val lookup = CompletableDeferred<Unit>()
        val repo =
            CollectionFakeRepository(
                twoTileCollection()
                    .copy(
                        tiles =
                            twoTileCollection().tiles.map {
                                it.copy(windowId = null, paneId = null)
                            },
                    ),
            )
        val raw = FakeTerminalService()
        val terminal = raw
        lateinit var workspace: WorkspaceCoordinator
        // Tiles stand presented, as the desktop (not part of this test) shows them: each attaches
        // only once presented.
        val presentation = Any()
        val exits = ExitBarrier()
        workspace =
            testWorkspace(
                terminal,
                tasks,
                { workspace.serviceStarted(it) },
                exitBarrier = exits,
                createController = { host, id, target, tileOwner, energy, boundary, owner ->
                    TerminalController(
                            host,
                            id,
                            target,
                            tileOwner,
                            energy,
                            boundary,
                            TerminalEngineFactory { FakeTerminalEngine() },
                            Programs.all,
                            owner,
                            Dispatchers.Main.immediate,
                            detachDispatcher = Dispatchers.Main.immediate,
                            freshLiveReporter = {},
                        )
                        .also { it.showPresentation(presentation) }
                },
            )
        val owner =
            CollectionCoordinator(
                repo,
                FakePreferencesRepository(),
                collectionHosts(catalog, lookup),
                workspace,
                tasks,
                exits,
                clients = noClients,
                sessions = noSessions,
            )
        val popups =
            testDesktopPopups().apply {
                drawer.open = true
                model = DrawerModel(editable = true)
            }
        val reconnector = TileReconnector(owner, noSessions, NoTargets, tasks)
        try {
            onMain { owner.foregroundEntry() }
            content {
                MaterialTheme {
                    Box(Modifier.size(411.dp, 891.dp)) {
                        DesktopPopupsContent(
                            owner = owner,
                            popups = popups,
                            host = noopDrawerHost,
                            routes = noopDesktopRoutes,
                            selection = noopSelectionHost,
                            edits = noopPaneEdits,
                            reconnector = reconnector,
                            panels = desktopTestPanels,
                        )
                    }
                }
            }
            compose.runOnIdle {
                assertNotNull(owner.state.value.saved)
                assertTrue(owner.state.value.attention.isEmpty())
                assertEquals("pending catalog lookup must not admit any session", 0, raw.openCalls)
                lookup.complete(Unit)
            }
            compose.onNodeWithTag("Tile b: Needs attention").assertExists()
            compose
                .onAllNodesWithText(
                    "Removed host · Needs attention · Saved host is missing. Choose a host/session.",
                    substring = true,
                )
                .assertCountEquals(2)
            compose.runOnIdle {
                catalog.value = HostCatalog(hosts = listOf(host()))
                owner.resume()
                shadowOf(Looper.getMainLooper()).idle()
            }
            // The fake's session isn't the saved one: gone, not a failure to retry.
            compose.onNodeWithTag("Tile b: Session gone").assertExists()
            compose.onAllNodesWithText("Host · Session gone", substring = true).assertCountEquals(2)
            compose.runOnIdle {
                raw.suspendGate = CompletableDeferred()
                popups.model = popups.model.copy(editable = false)
            }
            compose.onNodeWithText("Exit").performScrollTo().performClick()
            compose.runOnIdle { popups.drawer.open = true }
            compose.onNodeWithText("Disconnecting — finish Exit").assertIsDisplayed()
            compose.onNodeWithTag("Tile b: Disconnecting").assertExists()
            compose.onNodeWithText("Resume").assertIsNotEnabled()
            compose.onNodeWithText("Add tile").assertIsNotEnabled()
            // Tile actions live behind each row's menu, which Exit disables with the row itself.
            compose.onNodeWithTag("Tile b: Disconnecting").assertIsNotEnabled()
            compose
                .onAllNodes(hasContentDescription("More actions for", substring = true))
                .fetchSemanticsNodes()
                .also { assertEquals(2, it.size) }
            compose
                .onAllNodes(hasContentDescription("More actions for", substring = true))
                .assertAll(isNotEnabled())
            compose.onNodeWithText("Exited — Resume to reconnect").assertDoesNotExist()
            compose.onNodeWithText("Retry Exit").performScrollTo().performClick()
            compose.runOnIdle {
                raw.suspendGate!!.complete(Unit)
                popups.drawer.open = true
                shadowOf(Looper.getMainLooper()).idle()
            }
            compose.onNodeWithText("Exited — Resume to reconnect").assertIsDisplayed()
        } finally {
            tasks.cancel()
        }
    }

    @Test
    fun navigationChromeUnboundWindowsHaveExplicitDisabledStates() {
        // The focused tile's window steps, beside it in its card.
        val saved = mutableStateOf(SavedCollection())
        val navigated = mutableListOf<NavigationRequest>()
        val labels = mutableStateOf<Map<String, String>>(emptyMap())
        content {
            MaterialTheme {
                Column(Modifier.size(320.dp, 180.dp)) {
                    WindowStepper(saved.value, true, { navigated += it }, labels.value)
                }
            }
        }
        compose
            .onNodeWithContentDescription("Window navigation: No bound window")
            .assertIsDisplayed()
        for (label in listOf("Previous Window", "Next Window")) compose
            .onNodeWithContentDescription(label)
            .assertIsNotEnabled()
        // Steppers are the only navigation input: no swipe strip or hint remains.
        compose.onNodeWithText("Swipe to switch").assertDoesNotExist()
        compose
            .onNode(hasContentDescription("Window navigation:", substring = true))
            .performTouchInput { swipeLeft() }
        compose.runOnIdle { saved.value = navigationCollection().copy(focusedTileId = null) }
        compose.onNodeWithContentDescription("Next Window").assertIsNotEnabled()
        assertTrue(navigated.isEmpty())
        compose.runOnIdle { saved.value = navigationCollection().copy(focusedTileId = "a") }
        compose.onNodeWithText("1/2").assertIsDisplayed()
        compose
            .onNodeWithContentDescription(
                "Window navigation: Window · 1/2",
            )
            .assertIsDisplayed()
        compose.runOnIdle { labels.value = mapOf("a" to "Editor") }
        compose.onNodeWithContentDescription("Window navigation: Editor · 1/2").assertIsDisplayed()
        compose.onNodeWithContentDescription("Next Window").performClick()
        assertEquals(listOf(saved.value.navigationRequest(NavigationKind.WINDOW, 1)), navigated)
    }

    @Test
    fun everyDrawerIconDrawsInComposeUnderItsName() {
        // The icons' vectors (DrawerFocusTest) as Compose draws them: each shows, named, none left
        // out.
        content {
            MaterialTheme {
                Column {
                    for (row in drawerIcons().chunked(8)) Row {
                        for (icon in row) Icon(icon, icon.name)
                    }
                }
            }
        }
        for (icon in drawerIcons()) compose
            .onNodeWithContentDescription(icon.name)
            .assertIsDisplayed()
    }

    @Test
    fun theDrawersFocusedTileCardNamesItsHostOnlyBesideAnotherTitle() {
        // As the tile's chip names it: a title that is the host's has no host line under it.
        val focus = mutableStateOf<DrawerFocus?>(DrawerFocus("Editor", "Build box", emptyList()))
        val drawer = WorkspaceDrawerState().apply { open = true }
        content {
            MaterialTheme {
                Box(Modifier.size(360.dp, 900.dp)) {
                    WorkspaceDrawer(
                        drawer,
                        DrawerContent(
                            DrawerAction("Add tile", DrawerIcons.Add, true) {},
                            focus.value,
                            emptyList(),
                            DrawerAction(
                                "Exit",
                                DrawerIcons.Exit,
                                true,
                                detail = "Disconnect all and close the app",
                            ) {},
                        ),
                        window = {},
                    )
                }
            }
        }
        compose.onNodeWithText("Editor").assertIsDisplayed()
        compose.onNodeWithText("Build box").assertIsDisplayed()
        compose.runOnIdle { focus.value = DrawerFocus("Build box", "", emptyList()) }
        compose.onAllNodesWithText("Build box").assertCountEquals(1)
        compose.runOnIdle { focus.value = null }
        compose.onNodeWithText("Tap a tile to act on it").assertIsDisplayed()
        compose.onAllNodesWithText("Build box").assertCountEquals(0)
    }

    @Test
    fun collectionActionsAndExitResumePreserveHiddenOwners() {
        val tasks = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val catalog = MutableStateFlow(HostCatalog(hosts = listOf(host())))
        val hosts =
            object : HostRepository {
                override val catalog = catalog

                override suspend fun snapshot() = catalog.value

                override suspend fun upsert(host: SavedHost) = Unit

                override suspend fun delete(id: String) = Unit

                override suspend fun setFavorite(id: String, favorite: Boolean) = Unit
            }
        val repo = CollectionFakeRepository(twoTileCollection().copy(autoResume = false))
        val raw = FakeTerminalService()
        val terminal =
            object : TerminalService by raw {
                override suspend fun openChecked(
                    host: SavedHost,
                    sessionId: ULong,
                    expected: com.tntmux.ffi.SessionIdentity?,
                    listener: TerminalListener,
                ): TerminalConnection {
                    raw.connections +=
                        FakeConnection(
                            snapshot()
                                .copy(
                                    sessionId = sessionId,
                                    identity = identity.toCore(),
                                    windows =
                                        snapshot().windows.map { w ->
                                            if (sessionId == 43uL)
                                                w.copy(
                                                    id = 3u,
                                                    panes = w.panes.map { it.copy(id = 8u) },
                                                )
                                            else w
                                        },
                                ),
                        )
                    return raw.openChecked(host, sessionId, expected, listener)
                }
            }
        lateinit var workspace: WorkspaceCoordinator
        // Tiles stand presented, as the desktop (not part of this test) shows them: each attaches
        // only once presented.
        val presentation = Any()
        val exits = ExitBarrier()
        workspace =
            testWorkspace(
                terminal,
                tasks,
                { workspace.serviceStarted(it) },
                exitBarrier = exits,
                hostCatalog = catalog,
                createController = { host, id, target, tileOwner, energy, boundary, owner ->
                    TerminalController(
                            host,
                            id,
                            target,
                            tileOwner,
                            energy,
                            boundary,
                            TerminalEngineFactory { FakeTerminalEngine() },
                            Programs.all,
                            owner,
                            Dispatchers.Main.immediate,
                            detachDispatcher = Dispatchers.Main.immediate,
                            freshLiveReporter = {},
                        )
                        .also { it.showPresentation(presentation) }
                },
            )
        val owner =
            CollectionCoordinator(
                repo,
                FakePreferencesRepository(),
                hosts,
                workspace,
                tasks,
                exits,
                newId = { "extra" },
                clients = noClients,
                sessions = noSessions,
            )
        var chosen: String? = null
        var located: String? = null
        var connections = 0
        val popups =
            testDesktopPopups(chooseTarget = { chosen = it }).apply {
                drawer.open = true
                model = DrawerModel(editable = true)
            }
        val drawerHost =
            object : DesktopDrawerHost by noopDrawerHost {
                override fun locate(tileId: String) {
                    located = tileId
                }
            }
        val routes =
            object : DesktopRoutes by noopDesktopRoutes {
                override fun connections() {
                    connections++
                }
            }
        val reconnector = TileReconnector(owner, noSessions, NoTargets, tasks)
        try {
            onMain { owner.foregroundEntry(deliberate = false) }
            content {
                MaterialTheme {
                    Box(Modifier.size(411.dp, 891.dp)) {
                        DesktopPopupsContent(
                            owner = owner,
                            popups = popups,
                            host = drawerHost,
                            routes = routes,
                            selection = noopSelectionHost,
                            edits = noopPaneEdits,
                            reconnector = reconnector,
                            panels = desktopTestPanels,
                        )
                    }
                }
            }
            compose.onNodeWithText("Exited — Resume to reconnect").assertIsDisplayed()
            compose.onNodeWithText("Resume").performClick()
            compose.runOnIdle {
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals("${owner.state.value}; ${workspace.state.value}", 2, raw.openCalls)
                popups.drawer.open = true
            }
            // All open tiles are listed under Open tiles with their host and live status.
            compose.onNodeWithText("Open tiles").assertIsDisplayed()
            compose.onAllNodesWithText("Host · Live").assertCountEquals(2)
            compose.onNodeWithTag("Tile a: Live").performClick()
            compose.runOnIdle {
                assertEquals("a", located)
                assertFalse(popups.drawer.open)
                popups.drawer.open = true
            }
            tileAction("b", "Fullscreen")
            compose.runOnIdle {
                assertEquals("b", repo.saved.fullscreenTileId)
                assertFalse(popups.drawer.open)
                popups.drawer.open = true
            }
            tileAction("b", "Choose session")
            compose.runOnIdle {
                assertEquals("b", chosen)
                assertFalse(popups.drawer.open)
                popups.drawer.open = true
            }
            tileAction("a", "Label tile…")
            compose.runOnIdle {
                assertEquals("a", popups.labeling)
                popups.labeling = null
                popups.drawer.open = true
            }
            tileAction("a", "Title bar color…")
            compose.runOnIdle {
                assertEquals("a", popups.coloring)
                popups.coloring = null
                popups.drawer.open = true
            }
            compose.onNodeWithText("Add tile").performScrollTo().performClick()
            compose.runOnIdle {
                assertEquals(1, connections)
                popups.drawer.open = true
            }
            compose.onNodeWithText("Connections").performScrollTo().performClick()
            compose.runOnIdle {
                assertEquals(2, connections)
                assertEquals(2, raw.openCalls)
                popups.drawer.open = true
            }
            compose.onNodeWithText("Exit").performScrollTo().performClick()
            compose.waitUntil { !owner.state.value.exiting }
            compose.runOnIdle { popups.drawer.open = true }
            compose.onNodeWithText("Exited — Resume to reconnect").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(2, repo.saved.tiles.size)
                assertEquals(listOf(1, 1), raw.connections.map { it.detaches })
            }
            compose.onAllNodesWithText("Host · Disconnected").assertCountEquals(2)
            tileAction("a", "Close tile")
            compose.runOnIdle { assertEquals(1, repo.saved.tiles.size) }
        } finally {
            tasks.cancel()
        }
    }
}

/** What these collections list of a host's tmux clients and sessions: none. */
private val noClients = TmuxClientService { _, _ -> emptyList() }
private val noSessions = SessionService { emptyList() }
