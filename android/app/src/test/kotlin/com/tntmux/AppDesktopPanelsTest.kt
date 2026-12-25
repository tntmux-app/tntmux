package com.tntmux

import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.view.descendants
import com.tntmux.core.connections.SessionService
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.SavedTile
import com.tntmux.core.testing.NoWorkspaceEnergy
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.TileReconnector
import com.tntmux.feature.desktop.DesktopRoutes
import com.tntmux.feature.desktop.DesktopView
import com.tntmux.feature.desktop.TilePicker
import com.tntmux.feature.desktop.TileRates
import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.TntmuxException
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AppDesktopPanelsTest : AppRobolectricHostTest() {
    @Test
    fun theDesktopOpensTheExtraKeysEditorAndRoutesToSettings() {
        val fixture =
            SavedWorkspaceFixture(
                desktopCollection(),
                preferences = SavedPreferences(keysWithoutKeyboard = true),
                native = true,
            )
        val asked = mutableListOf<String>()
        var desktop: DesktopView? = null

        fun openDrawer() {
            val view = checkNotNull(desktop)
            // Start above the extra-keys row, which is visible when the editor closes.
            val y = compose.runOnUiThread { view.height / 2f }
            touchView(view, MotionEvent.ACTION_DOWN, Triple(0, 5f, y))
            idle(350)
            touchView(view, MotionEvent.ACTION_MOVE, Triple(0, 250f, y))
            touchView(view, MotionEvent.ACTION_UP, Triple(0, 250f, y))
            compose.waitUntil(3_000) {
                idle(16)
                compose.onAllNodesWithText("Settings").fetchSemanticsNodes().isNotEmpty()
            }
        }

        try {
            compose.runOnUiThread {
                desktop =
                    mount(
                        fixture,
                        object : DesktopRoutes {
                            override fun connections() = error("Unexpected connections")

                            override fun settings() {
                                asked += "settings"
                            }

                            override fun chooseSession(tile: SavedTile) =
                                error("Unexpected session picker")

                            override fun hostSettings(hostId: String) =
                                error("Unexpected host keys")
                        },
                    )
            }
            compose.waitUntil(3_000) {
                idle(16)
                fixture.owner.state.value.saved != null
            }
            // The row's ellipsis opens the real editor. A touch reaches the drawer after the editor
            // closes.
            val view = checkNotNull(desktop)
            compose.waitUntil(3_000) {
                idle(16)
                compose.runOnUiThread {
                    view.descendants.any {
                        it.contentDescription == "Edit extra keys" &&
                            it.isShown &&
                            it.width > 0 &&
                            it.height > 0
                    }
                }
            }
            val touch = compose.runOnUiThread {
                val button =
                    view.descendants.single {
                        it.contentDescription == "Edit extra keys" && it.isShown
                    }
                val parent = IntArray(2).also(view::getLocationOnScreen)
                val child = IntArray(2).also(button::getLocationOnScreen)
                Triple(
                    0,
                    child[0] - parent[0] + button.width / 2f,
                    child[1] - parent[1] + button.height / 2f,
                )
            }
            touchView(view, MotionEvent.ACTION_DOWN, touch)
            touchView(view, MotionEvent.ACTION_UP, touch)
            idle(16)
            compose.onNodeWithText("Reset to defaults").assertExists()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Reset to defaults").assertDoesNotExist()

            // Drawer Settings routes out to the Navigation 3 Settings screen.
            openDrawer()
            compose.onNodeWithText("Settings").performScrollTo().performClick()
            assertEquals(listOf("settings"), asked)
        } finally {
            compose.runOnUiThread {
                desktop?.release()
                activity.get().setContent {}
                fixture.close()
            }
        }
    }

    @Test
    fun theDesktopTrustPanelPinsOnlyAfterExplicitAcceptance() {
        val saved = desktopCollection()
        val fixture =
            SavedWorkspaceFixture(saved.copy(tiles = listOf(saved.tiles.first())), native = true)
        val contact =
            HostKeyFirstContact(
                "host",
                22u,
                "ssh-ed25519",
                "SHA256:desktop",
                "ssh-ed25519 AAAA",
                emptyList(),
            )
        val unknown = TntmuxException.HostKeyUnknown(contact, RetryClass.NEEDS_USER)
        var desktop: DesktopView? = null
        fun awaitState(matches: (TerminalUiState?) -> Boolean) =
            compose.waitUntil(3_000) {
                idle(16)
                matches(compose.runOnUiThread { fixture.owner.controller("a")?.state?.value })
            }
        fun assertPrompt() {
            awaitState { it is TerminalUiState.TrustPrompt }
            compose.onNodeWithText("First connection").assertIsDisplayed()
            compose.onNodeWithText("Fingerprint: SHA256:desktop").assertIsDisplayed()
        }
        try {
            compose.runOnUiThread {
                fixture.raw.openFailures += unknown
                desktop = mount(fixture)
            }
            assertPrompt()
            compose.onNodeWithText("Cancel").performClick()
            awaitState {
                it == TerminalUiState.Failed("Connection cancelled. No host key was pinned.")
            }
            compose.onNodeWithText("Pin & connect").assertDoesNotExist()
            compose.runOnUiThread {
                assertEquals(emptyList<HostKeyFirstContact>(), fixture.raw.accepted)
                assertEquals(1, fixture.raw.openCalls)
                fixture.raw.openFailures += unknown
                checkNotNull(fixture.owner.controller("a")).retry()
            }
            assertPrompt()
            compose.onNodeWithText("Pin & connect").performClick()
            awaitState { it is TerminalUiState.Live }
            assertEquals(listOf(contact), compose.runOnUiThread { fixture.raw.accepted.toList() })
            compose.onNodeWithText("Pin & connect").assertDoesNotExist()
        } finally {
            compose.runOnUiThread {
                desktop?.release()
                activity.get().setContent {}
                fixture.close()
            }
        }
    }

    @Test
    fun theDesktopSignInPanelOpensThePresentedLink() {
        val url = "https://login.example/desktop"
        val opened = mutableListOf<String>()
        val handler =
            object : UriHandler {
                override fun openUri(uri: String) {
                    opened += uri
                }
            }
        content {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                appDesktopPanels.trust.signIn(url, Modifier)
            }
        }
        compose.onNodeWithText("Sign in").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(url), opened) }
    }

    private fun mount(fixture: SavedWorkspaceFixture, routes: DesktopRoutes? = null): DesktopView {
        val view =
            DesktopView(
                    activity.get(),
                    fixture.owner,
                    TilePicker(
                        activity.get().resources,
                        fixture.owner,
                        PickerTargets(),
                        fixture.tasks,
                    ),
                    TileReconnector(
                        fixture.owner,
                        SessionService { emptyList() },
                        PickerTargets(),
                        fixture.tasks,
                    ),
                    appDesktopPanels,
                    NoWorkspaceEnergy,
                    TileRates(),
                )
                .apply { this.routes = routes }
        activity
            .get()
            .setContentView(
                FrameLayout(activity.get()).apply {
                    addView(view, FrameLayout.LayoutParams(400, 302))
                },
            )
        view.shown = true
        fixture.owner.foregroundEntry(deliberate = false)
        fixture.owner.resume()
        return view
    }
}
