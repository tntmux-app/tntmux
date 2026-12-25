package com.tntmux.feature.desktop

import android.content.Intent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.tntmux.core.connections.CreatedWindow
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.TmuxTargetService
import com.tntmux.core.connections.WindowList
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.core.ui.signInMessage
import com.tntmux.core.workspace.ReconnectAction
import com.tntmux.core.workspace.ReconnectListing
import com.tntmux.core.workspace.ReconnectState
import com.tntmux.core.workspace.ReconnectTiles
import com.tntmux.core.workspace.TileReconnector
import com.tntmux.core.workspace.friendlyHostName
import com.tntmux.core.workspace.signInHost
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
class DesktopReconnectSheetTest : DesktopComposeHostTest() {
    @Test
    fun theReconnectSheetShowsWhatItsHostRunsAndActsOnlyOnAChoiceMade() {
        // The sheet over the desktop for a tile whose tmux session or window has gone.
        val did = mutableListOf<String>()
        val edit = WindowSummary(0u, 0u, "edit", false, "edit")
        val build = WindowSummary(1u, 1u, "build", true, "build")
        val work =
            SessionSummary(
                0u,
                "work",
                2u,
                0u,
                "now",
                identity,
                WindowList(listOf(edit, build)),
                "work",
            )
        val choices =
            listOf(
                ReconnectRow(
                    ReconnectRowKind.ALL,
                    "Reconnect all 2 tiles by name",
                    "Each to its session and window names: “build”, “edit”",
                    ReconnectAction.All(emptyList()),
                ),
                ReconnectRow(
                    ReconnectRowKind.SUGGESTED,
                    "work › build",
                    "Same session and window names",
                    ReconnectAction.Window("a", work, build),
                ),
                ReconnectRow(
                    ReconnectRowKind.SESSION,
                    "work",
                    "2 windows",
                    ReconnectAction.Window("a", work, build),
                ),
                ReconnectRow(
                    ReconnectRowKind.WINDOW,
                    "edit",
                    null,
                    ReconnectAction.Window("a", work, edit),
                ),
                ReconnectRow(ReconnectRowKind.WINDOW, "zsh", "In “logs”", null),
            )
        val state = mutableStateOf(ReconnectState("a", host(), ReconnectListing.Loading))
        val rows = mutableStateOf<List<ReconnectRow>?>(null)
        val actions =
            ReconnectSheetActions(
                { did += "choose ${it::class.simpleName}" },
                { did += "refresh" },
                { did += "new $it" },
                { did += "another host" },
                { did += "close tile" },
                { did += "dismiss" },
            )
        content {
            MaterialTheme {
                ReconnectSheet(
                    "Reconnect “build”",
                    "devbox",
                    "devbox · session “work” is gone",
                    state.value,
                    rows.value,
                    "work",
                    listOf("scratch"),
                    null,
                    actions,
                    trustUi = desktopTestPanels.trust,
                )
            }
        }
        compose.onNodeWithText("Reconnect “build”").assertExists()
        compose.onNodeWithText("devbox · session “work” is gone").assertExists()
        compose.onNodeWithText("Looking for sessions on devbox…").assertExists()
        // A listing that failed says why, with Try again.
        compose.runOnIdle {
            state.value =
                state.value.copy(
                    listing = ReconnectListing.Failed("The host could not be reached."),
                )
        }
        compose.onNodeWithText("The host could not be reached.").assertExists()
        compose.onNodeWithText("Try again").performClick()
        compose.runOnIdle { assertEquals(listOf("refresh"), did) }
        // Listed: the one-tap rows, then the host's sessions over their windows; one another tile
        // shows takes no tap.
        compose.runOnIdle {
            state.value = state.value.copy(listing = ReconnectListing.Listed(listOf(work)))
            rows.value = choices
        }
        compose.onNodeWithText("On devbox").assertExists()
        compose.onNodeWithText("Same session and window names").assertExists()
        compose.onNodeWithTag("Reconnect Reconnect all 2 tiles by name").performClick()
        compose.onNodeWithTag("Reconnect work › build").performClick()
        compose.onNodeWithTag("Reconnect session work").performClick()
        compose.onNodeWithTag("Reconnect window edit").performClick()
        compose.onNodeWithTag("Reconnect window zsh").assertHasNoClickAction()
        compose.onNodeWithText("In “logs”").assertExists()
        compose.runOnIdle {
            assertEquals(
                listOf("refresh", "choose All", "choose Window", "choose Window", "choose Window"),
                did,
            )
        }
        // A new session: its name, from the tile's old one, checked as tmux checks it.
        compose.onNodeWithTag("Reconnect new session").performClick()
        val name = compose.onNodeWithTag("Reconnect session name")
        name.assertTextContains("work")
        name.performTextReplacement("scratch")
        compose.onNodeWithText("A session with that name already exists.").assertExists()
        compose.onNodeWithText("Start").assertIsNotEnabled()
        name.performTextReplacement("notes")
        compose.onNodeWithText("Start").performClick()
        compose.runOnIdle { assertEquals("new notes", did.last()) }
        // While a choice runs nothing else acts; a failed one says why.
        compose.runOnIdle { state.value = state.value.copy(pending = true) }
        compose.onNodeWithTag("Reconnect work › build").assertIsNotEnabled()
        compose.onNodeWithTag("Reconnect window edit").assertHasNoClickAction()
        compose.onNodeWithText("Start").assertIsNotEnabled()
        compose.onNodeWithText("Close tile").assertIsNotEnabled()
        compose.onNodeWithText("Another host…").assertIsNotEnabled()
        compose.runOnIdle {
            state.value =
                state.value.copy(pending = false, error = "That target already has a tile.")
        }
        compose.onNodeWithTag("Reconnect error").assertTextEquals("That target already has a tile.")
        // A host running nothing says so; then Close tile, Another host… and Cancel.
        compose.runOnIdle { rows.value = emptyList() }
        compose.onNodeWithText("No tmux sessions are running.").assertExists()
        compose.onNodeWithText("Close tile").performClick()
        compose.onNodeWithText("Another host…").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle {
            assertEquals(listOf("close tile", "another host", "dismiss"), did.takeLast(3))
        }
    }

    @Test
    fun theDesktopsReconnectSheetShowsOnlyWhileOpenForATileStillThere() {
        val f = SavedWorkspaceFixture(twoTileCollection().copy(autoResume = false))
        val refusing =
            object : TmuxTargetService {
                override suspend fun newSession(host: SavedHost, name: String): CreatedWindow =
                    error("tmux refused the session")

                override suspend fun newWindow(
                    host: SavedHost,
                    session: SessionSummary,
                    name: String,
                ): CreatedWindow = error("tmux refused the window")
            }
        val unlisted =
            TileReconnector(f.owner, SessionService { error("offline") }, refusing, f.tasks)
        val empty = TileReconnector(f.owner, SessionService { emptyList() }, refusing, f.tasks)
        val reconnector = mutableStateOf(unlisted)
        val saved = mutableStateOf(twoTileCollection())
        val chosen = mutableListOf<String>()
        val routes =
            object : DesktopRoutes {
                override fun connections() = Unit

                override fun settings() = Unit

                override fun chooseSession(tile: SavedTile) {
                    chosen += tile.id
                }

                override fun hostSettings(hostId: String) = Unit
            }
        try {
            content {
                MaterialTheme {
                    DesktopReconnectSheet(
                        f.owner,
                        reconnector.value,
                        routes,
                        saved.value,
                        ReconnectTiles(),
                        trustUi = desktopTestPanels.trust,
                    )
                }
            }
            compose.onNodeWithText("Cancel").assertDoesNotExist()
            // The reconnector makes a session only for a tile that the loaded collection holds.
            onMain { f.owner.foregroundEntry(deliberate = false) }
            // Open, before the desktop has drawn its tile: titled by its host. A listing that fails
            // says so.
            compose.runOnIdle { unlisted.open("a", host()) }
            compose.onNodeWithText("Reconnect “${friendlyHostName(host())}”").assertExists()
            compose.onNodeWithText("The sessions could not be listed.").assertExists()
            // Its tile closed: nothing, until the desktop closes the sheet too.
            compose.runOnIdle { saved.value = saved.value.copy(tiles = saved.value.tiles.drop(1)) }
            compose.onNodeWithText("Cancel").assertDoesNotExist()
            // A host running nothing: a new session that tmux refuses says why. Another host…
            // leaves for the host chooser, by default the tile's Choose session.
            compose.runOnIdle {
                saved.value = twoTileCollection()
                reconnector.value = empty
                empty.open("a", host())
            }
            compose.onNodeWithText("No tmux sessions are running.").assertExists()
            compose.onNodeWithTag("Reconnect new session").performClick()
            compose.onNodeWithTag("Reconnect session name").performTextReplacement("notes")
            compose.onNodeWithText("Start").performClick()
            compose.onNodeWithTag("Reconnect error").assertTextEquals("tmux refused the session")
            compose.onNodeWithText("Another host…").performClick()
            compose.runOnIdle {
                assertEquals(listOf("a"), chosen)
                assertNull(empty.state.value)
            }
        } finally {
            compose.runOnIdle {
                unlisted.close()
                empty.close()
                f.close()
            }
        }
    }

    @Test
    fun theReconnectSheetOffersTheTailscaleSignInWhileItsListingIsHeld() {
        val f = SavedWorkspaceFixture(twoTileCollection().copy(autoResume = false))
        val held = CompletableDeferred<List<SessionSummary>>()
        val creating = CompletableDeferred<CreatedWindow>()
        val targets =
            object : TmuxTargetService {
                override suspend fun newSession(host: SavedHost, name: String): CreatedWindow =
                    creating.await()

                override suspend fun newWindow(
                    host: SavedHost,
                    session: SessionSummary,
                    name: String,
                ): CreatedWindow = creating.await()
            }
        val reconnector =
            TileReconnector(f.owner, SessionService { held.await() }, targets, f.tasks)
        val routes = noopDesktopRoutes
        val link = "https://login.tailscale.com/a/held"
        val looking = "Looking for sessions on ${friendlyHostName(host())}…"
        fun opened(): String =
            shadowOf(activity.get())
                .nextStartedActivity
                .also { assertEquals(Intent.ACTION_VIEW, it.action) }
                .dataString!!
        try {
            // A choice reads the workspace's tiles: loaded first.
            onMain { f.owner.foregroundEntry(deliberate = false) }
            compose.waitUntil(3_000) { compose.runOnUiThread { f.owner.state.value.saved != null } }
            content {
                MaterialTheme {
                    DesktopReconnectSheet(
                        f.owner,
                        reconnector,
                        routes,
                        twoTileCollection(),
                        ReconnectTiles(),
                        trustUi = desktopTestPanels.trust,
                    )
                }
            }
            compose.runOnIdle { reconnector.open("a", host()) }
            compose.onNodeWithText(looking).assertExists()
            compose.onNodeWithText("Sign in").assertDoesNotExist()
            // Another address's held login isn't this host's; this host's, arriving while the sheet
            // shows, is offered.
            compose.runOnIdle {
                f.raw.signIns.value = mapOf(host().copy(port = 22).signInHost to link)
            }
            compose.onNodeWithText("Sign in").assertDoesNotExist()
            compose.runOnIdle { f.raw.signIns.value = mapOf(host().signInHost to link) }
            compose.onNodeWithText(activity.get().resources.signInMessage(link)).assertIsDisplayed()
            compose.onNodeWithText("Sign in").performClick()
            compose.runOnIdle { assertEquals(link, opened()) }
            // Signing in ends the wait; the same listing then completes.
            compose.runOnIdle { f.raw.signIns.value = emptyMap() }
            compose.onNodeWithText("Sign in").assertDoesNotExist()
            compose.onNodeWithText(looking).assertExists()
            compose.runOnIdle { held.complete(emptyList()) }
            compose.onNodeWithText("No tmux sessions are running.").assertExists()
            // Listed, with nothing waiting on it, the sheet doesn't offer another tile's held
            // login.
            compose.runOnIdle { f.raw.signIns.value = mapOf(host().signInHost to link) }
            compose.onNodeWithText("Sign in").assertDoesNotExist()
            // A choice can wait on a held login too: offered while it's pending, and gone with its
            // end.
            compose.onNodeWithTag("Reconnect new session").performClick()
            compose.onNodeWithTag("Reconnect session name").performTextReplacement("notes")
            compose.onNodeWithText("Start").performClick()
            compose.runOnIdle { assertTrue(reconnector.state.value!!.pending) }
            compose.onNodeWithText("Sign in").assertIsDisplayed()
            // Its end, the login still held for another, takes the prompt with it.
            compose.runOnIdle {
                creating.completeExceptionally(IllegalStateException("tmux refused it"))
            }
            compose.onNodeWithTag("Reconnect error").assertTextEquals("tmux refused it")
            compose.onNodeWithText("Sign in").assertDoesNotExist()
        } finally {
            compose.runOnIdle {
                reconnector.close()
                f.close()
            }
        }
    }
}
