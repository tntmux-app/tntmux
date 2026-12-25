package com.tntmux.feature.desktop

import android.os.Looper
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.cancel
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.height
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.left
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.top
import androidx.compose.ui.test.width
import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.WindowList
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.connections.toCore
import com.tntmux.core.connections.userMessage
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionBarColor
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.core.testing.writeOutput
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.ui.signInMessage
import com.tntmux.core.workspace.GridUpdateState
import com.tntmux.core.workspace.RecoveryPolicy
import com.tntmux.core.workspace.TargetLoss
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.TileReconnector
import com.tntmux.core.workspace.lostTarget
import com.tntmux.core.workspace.signInHost
import com.tntmux.core.workspace.toCore
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.TntmuxException
import com.tntmux.terminal.gl.TerminalGlFill
import com.tntmux.terminal.termlib.chromeForTesting
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
class DesktopTileStatusTest : DesktopComposeHostTest() {
    @Test
    fun anOpenTileRowsTitleBarColorOpensItsTilesDialog() {
        // An Open tiles row's ⋮ has the tile menu's Title bar color… item.
        val f = workspaceFixture(twoTileCollection().copy(autoResume = false))
        val popups =
            testDesktopPopups().apply {
                drawer.open = true
                model = DrawerModel(editable = true)
            }
        val reconnector =
            TileReconnector(f.owner, SessionService { emptyList() }, NoTargets, f.tasks)
        try {
            onMain { f.owner.foregroundEntry(deliberate = false) }
            content {
                MaterialTheme {
                    androidx.compose.foundation.layout.Box(
                        androidx.compose.ui.Modifier.size(
                            androidx.compose.ui.unit.Dp(411f),
                            androidx.compose.ui.unit.Dp(891f),
                        ),
                    ) {
                        DesktopPopupsContent(
                            f.owner,
                            popups,
                            noopDrawerHost,
                            noopDesktopRoutes,
                            noopSelectionHost,
                            noopPaneEdits,
                            reconnector,
                            desktopTestPanels,
                        )
                    }
                }
            }
            tileAction("b", "Title bar color…")
            // Offline with no name remembered, b's session has no row; its own and its connection's
            // do.
            compose.onNode(hasText("This tile") and isSelectable()).assertIsSelected()
            compose.onNode(hasText("Connection “Host”") and isSelectable()).assertExists()
            compose
                .onNode(hasText("Session", substring = true) and isSelectable())
                .assertDoesNotExist()
            compose.onNodeWithText("Color for this tile").assertExists()
            compose
                .onNodeWithContentDescription("Title bar color Amber")
                .performScrollTo()
                .performClick()
            compose.onNodeWithText("Save").performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.repo.saved.tiles.first { it.id == "b" }.barColor != null
            }
            compose.onNodeWithText("Color for this tile").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals("#E3A52B", f.repo.saved.tiles.first { it.id == "b" }.barColor)
                assertNull(f.repo.saved.tiles.first { it.id == "a" }.barColor)
            }
        } finally {
            compose.runOnIdle {
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aTitleBarColorChosenFromATilesMenuRepaintsItsSessionsBarsAndATilesOwnWins() {
        // Tiles a (focused) at 0..180 and b at 220..400 on a 400 by 302 desktop; tmux names both
        // sessions "main" here.
        val f =
            SavedWorkspaceFixture(
                desktopCollection(),
                native = true,
                transformSnapshot = { it.copy(sessionName = "main") },
            )
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        fun popups() = view!!.popups
        fun tap(x: Float, y: Float) {
            tap(view!!, x, y)
            frame()
        }
        fun bars() = compose.runOnUiThread {
            view!!.glView.chromeForTesting().layers.associate { layer ->
                val surface = layer.under.first() as TerminalGlFill
                (if (surface.left == 0) "a" else "b") to (layer.under[1] as TerminalGlFill).color
            }
        }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            val light = DesktopPalette.LIGHT
            assertEquals(
                mapOf("a" to light.primaryContainer, "b" to light.surfaceContainerHigh),
                bars(),
            )
            // a's chip opens its menu, and Title bar color… its dialog, which covers the desktop's
            // input as any dialog does.
            tap(20f, 12f)
            compose.onNodeWithTag("Title bar color a").performClick()
            assertTrue(
                compose.runOnUiThread {
                    popups().over && popups().coloring == "a" && popups().menu == null
                },
            )
            compose.onNode(hasText("Session “main”") and isSelectable()).performClick()
            compose
                .onNodeWithContentDescription("Title bar color Teal")
                .performScrollTo()
                .performClick()
            compose.onNodeWithText("Save").performClick()
            compose.waitUntil(2_000) {
                frame()
                compose.runOnUiThread { popups().coloring == null }
            }
            frame()
            assertEquals(
                listOf(SessionBarColor("host-id", "main", "#1E9E8A")),
                f.repo.saved.sessionColors,
            )
            val teal = 0xFF1E9E8A.toInt()
            assertEquals(
                "the session's bars, the focused one in full",
                mapOf("a" to teal, "b" to barColors(teal, false, light).background),
                bars(),
            )
            assertFalse(compose.runOnUiThread { popups().over })
            // b's own color then wins over its session's.
            val coral = 0xFFEF5A3A.toInt()
            runBlocking { assertTrue(f.owner.setTileColor("b", "#EF5A3A").await()) }
            frame()
            assertEquals(
                mapOf("a" to teal, "b" to barColors(coral, false, light).background),
                bars(),
            )
            // The dialog of a tile that goes closes, as does any once the desktop hides.
            compose.runOnUiThread { popups().coloring = "b" }
            frame()
            runBlocking { assertTrue(f.owner.closeTile("b").await()) }
            frame()
            assertNull(compose.runOnUiThread { popups().coloring })
            compose.runOnUiThread { popups().coloring = "a" }
            frame()
            compose.onNodeWithText("Color for session “main”").assertExists()
            compose.runOnUiThread { view!!.shown = false }
            frame()
            assertNull(compose.runOnUiThread { popups().coloring })
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDesktopsUnavailableWorkspaceKeepsExitAndRetry() {
        // With no saved workspace, a Compose screen with Exit and Retry covers the desktop.
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        var view: DesktopView? = null
        try {
            compose.runOnUiThread {
                f.repo.loadGate = CompletableDeferred()
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
            }
            compose.onNodeWithText("Loading workspace…").assertIsDisplayed()
            compose.onNodeWithText("Retry loading workspace").assertIsNotEnabled()
            compose.runOnUiThread {
                f.repo.loadFailure = java.io.IOException("unreadable")
                f.repo.loadGate!!.complete(Unit)
            }
            compose.onNodeWithText("Workspace unavailable").assertIsDisplayed()
            compose.onNodeWithText("Workspace could not be loaded. Retry.").assertIsDisplayed()
            // Exit works from here, and a failed one offers Retry Exit.
            compose.runOnUiThread { f.repo.writeFailure = java.io.IOException("unwritable") }
            compose.onNodeWithText("Exit").performClick()
            compose.onNodeWithText("Retry Exit").assertIsDisplayed()
            // Retry loads it, and the desktop shows with nothing over it.
            compose.runOnUiThread {
                f.repo.loadFailure = null
                f.repo.writeFailure = null
            }
            compose.onNodeWithText("Retry loading workspace").performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                f.owner.state.value.saved != null
            }
            idle(16)
            compose.onNodeWithText("Retry loading workspace").assertDoesNotExist()
            assertEquals(
                View.GONE,
                compose.runOnUiThread { view!!.getChildAt(view!!.childCount - 1).visibility },
            )
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aRetryingTileCountsDownASecondAtATimeAndRedrawsOnlyWhileItShows() {
        // A tile the workspace retries by itself shows when it tries next, a second at a time, and
        // Retry now brings
        // that forward. Here the workspace's clock is the looper's and its backoff has no jitter.
        val f =
            SavedWorkspaceFixture(
                desktopCollection().let { c -> c.copy(tiles = c.tiles.take(1)) },
                clock = { android.os.SystemClock.uptimeMillis() },
                policy = RecoveryPolicy { 1.0 },
            )
        f.checkFailure = TntmuxException.Connect(RetryClass.TRANSIENT)
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        fun status() = compose.runOnUiThread { view!!.scene.value.tiles["a"]?.body?.status }
        // Whether a retrying tile's countdown draws again when its second changes.
        fun counting() = compose.runOnUiThread { view!!.scene.value.countdown != null }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(800, 600))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            frame()
            // Its first attempt failed: the next in 1 s, then 2 s, then 4 s, each counted down a
            // second at a time.
            assertEquals("Next attempt in 1 s.", status())
            assertEquals(
                "The host could not be reached. Tailscale must be on and signed in on this phone.",
                compose.runOnUiThread {
                    view!!.scene.value.tiles.getValue("a").body!!.lines.single()
                },
            )
            idle(1_000)
            assertEquals("Next attempt in 2 s.", status())
            idle(2_000)
            assertEquals("Next attempt in 4 s.", status())
            assertTrue(counting())
            // Hidden, nothing counts down or redraws: a hidden desktop's frame publishes a new
            // empty
            // scene, so the scene stays the same past the second that would have shown.
            compose.runOnUiThread { view!!.shown = false }
            frame()
            assertFalse(counting())
            val hidden = compose.runOnUiThread { view!!.scene.value }
            idle(1_000)
            assertSame(hidden, compose.runOnUiThread { view!!.scene.value })
            // Shown again, it counts down from where the clock is, and its next second shows on
            // time with nothing else changing.
            compose.runOnUiThread { view!!.shown = true }
            frame()
            assertEquals("Next attempt in 3 s.", status())
            assertTrue(counting())
            idle(1_000)
            assertEquals("Next attempt in 2 s.", status())
            // A pinch on it, focused but with no live terminal to take touches, zooms the desktop
            // as anywhere.
            touchView(view!!, android.view.MotionEvent.ACTION_DOWN, Triple(0, 60f, 200f))
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 60f, 200f),
                Triple(1, 120f, 200f),
                index = 1,
            )
            for (spread in listOf(10f, 30f, 50f)) {
                idle(16)
                touchView(
                    view!!,
                    android.view.MotionEvent.ACTION_MOVE,
                    Triple(0, 60f - spread, 200f),
                    Triple(1, 120f + spread, 200f),
                )
            }
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_POINTER_UP,
                Triple(0, 10f, 200f),
                Triple(1, 170f, 200f),
                index = 1,
            )
            touchView(view!!, android.view.MotionEvent.ACTION_UP, Triple(0, 10f, 200f))
            compose.waitUntil(2_000) {
                frame()
                (f.repo.saved.viewport?.zoom ?: 1f) > 1f
            }
            runBlocking { assertTrue(f.owner.setViewport(DesktopViewport()).await()) }
            frame()
            // In fullscreen two fingers there leave fullscreen and the camera alone (three are the
            // desktop's).
            runBlocking { assertTrue(f.owner.fullscreen("a").await()) }
            frame()
            touchView(view!!, android.view.MotionEvent.ACTION_DOWN, Triple(0, 60f, 200f))
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 60f, 200f),
                Triple(1, 120f, 200f),
                index = 1,
            )
            for (spread in listOf(10f, 30f, 50f)) {
                idle(16)
                touchView(
                    view!!,
                    android.view.MotionEvent.ACTION_MOVE,
                    Triple(0, 60f - spread, 200f),
                    Triple(1, 120f + spread, 200f),
                )
            }
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_POINTER_UP,
                Triple(0, 10f, 200f),
                Triple(1, 170f, 200f),
                index = 1,
            )
            touchView(view!!, android.view.MotionEvent.ACTION_UP, Triple(0, 10f, 200f))
            frame()
            assertEquals("a", f.repo.saved.fullscreenTileId)
            assertEquals(DesktopViewport(), f.repo.saved.viewport)
            runBlocking { assertTrue(f.owner.fullscreen(null).await()) }
            frame()
            // Retry now: the host answers, the tile goes Live, and nothing is left counting.
            f.checkFailure = null
            val rect = compose.runOnUiThread {
                view!!
                    .painted
                    .tiles
                    .getValue("a")
                    .controls
                    .first { it.second.action == TileAction.RETRY }
                    .first
            }
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_DOWN,
                Triple(0, rect.left + rect.width / 2f, rect.top + rect.height / 2f),
            )
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_UP,
                Triple(0, rect.left + rect.width / 2f, rect.top + rect.height / 2f),
            )
            compose.waitUntil(3_000) {
                frame()
                f.owner.controller("a")?.state?.value is TerminalUiState.Live
            }
            assertNull(status())
            assertFalse(counting())
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDesktopsTilesShowTheirStatesAndNoticesWithButtonsThatActOnTheFirstTap() {
        // Each tile draws its terminal's messages, pages, and notices, or its offline body, on the
        // GL surface. Their
        // buttons act on the first tap, which also focuses another tile. Tiles a (focused) and b
        // start unconnected, and
        // c's host is gone from the catalog. At zoom 2 on an 800 by 600 desktop, their bodies fit.
        var paused = false
        val saved =
            desktopCollection().let { c ->
                c.copy(
                    autoResume = false,
                    viewport = DesktopViewport(0f, 0f, 2f),
                    tiles =
                        c.tiles +
                            c.tiles[1].copy(
                                id = "c",
                                hostId = alpha.id,
                                hostFingerprint = alpha.connectionFingerprint(),
                                bounds = TileRect(240f, 250f, 160f, 120f),
                            ),
                )
            }
        // Each session also has window 92. The workspace's clock runs real time, stepped past a
        // manual Retry's debounce below.
        var skew = 0L
        val f =
            SavedWorkspaceFixture(
                saved,
                native = true,
                clock = { System.nanoTime() / 1_000_000 + skew },
                transformSnapshot = { screen ->
                    val windows =
                        screen.windows +
                            screen.windows
                                .single()
                                .copy(
                                    id = 92u,
                                    name = "",
                                    active = false,
                                    panes =
                                        screen.windows.single().panes.map { it.copy(id = 109u) },
                                )
                    screen.copy(
                        windows =
                            if (!paused) windows
                            else
                                windows.map { w ->
                                    w.copy(panes = w.panes.map { it.copy(paused = true) })
                                },
                    )
                },
            )
        val panels = desktopTestPanels { state, accept, cancel ->
            AlertDialog(
                onDismissRequest = cancel,
                text = { Text("Fingerprint: ${state.contact.fingerprintSha256}") },
                confirmButton = { TextButton(onClick = accept) { Text("Pin & connect") } },
                dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } },
            )
        }
        var view: DesktopView? = null
        val asked = mutableListOf<String>()
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        fun body(tile: String) = compose.runOnUiThread { view!!.scene.value.tiles[tile]?.body }
        // A tile's notices while its terminal is live in the foreground, and null otherwise.
        fun notices(tile: String) = compose.runOnUiThread {
            view!!.scene.value.tiles[tile]?.takeIf { it.live }?.notices
        }
        fun controls(tile: String) = compose.runOnUiThread {
            view!!.painted.tiles[tile]?.controls.orEmpty().map { it.second.action }
        }
        fun state(tile: String) = f.owner.controller(tile)?.state?.value
        // The listener of a's latest connection (session 42).
        fun aListener() =
            f.raw.listeners[
                    f.raw.connections.indexOfLast { it.snapshots.first().sessionId == 42uL }]
        fun until(condition: () -> Boolean) =
            compose.waitUntil(3_000) {
                frame()
                condition()
            }
        // Choose session opens a tile's reconnect sheet; Cancel closes it.
        fun sheet() = compose.runOnUiThread { view!!.popups.reconnecting }
        fun dismissSheet() {
            compose.onNodeWithText("Cancel").performClick()
            until { sheet() == null }
        }
        try {
            compose.runOnUiThread {
                view =
                    testDesktopView(activity.get(), f.owner, panels = panels).apply {
                        routes =
                            object : DesktopRoutes by noopDesktopRoutes {
                                override fun chooseSession(tile: SavedTile) {
                                    asked += "choose ${tile.id}"
                                }

                                override fun hostSettings(hostId: String) {
                                    asked += "host keys $hostId"
                                }
                            }
                    }
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(800, 600))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
            }
            frame()
            // With no terminal yet, each tile's offline body.
            val offline =
                TileBody(
                    null,
                    listOf("Disconnected"),
                    listOf(
                        TileButton(TileAction.RESUME, "Resume"),
                        TileButton(TileAction.CHOOSE_SESSION, "Choose session"),
                    ),
                    stacked = true,
                )
            assertEquals(offline, body("a"))
            assertEquals(offline, body("b"))
            // b's first tap acts on its button and focuses it.
            tapControl(view!!, "b", TileAction.CHOOSE_SESSION)
            assertEquals("b", sheet())
            assertEquals(emptyList<String>(), asked)
            assertEquals("b", f.repo.saved.focusedTileId)
            dismissSheet()
            // Resume connects them; c's body says its host is gone.
            compose.runOnUiThread { f.checkGate = CompletableDeferred() }
            tapControl(view!!, "b", TileAction.RESUME)
            until {
                state("a") == TerminalUiState.Attaching && state("b") == TerminalUiState.Attaching
            }
            assertEquals(
                TileBody(
                    "Attaching terminal…",
                    listOf("Connecting and loading the server-canonical screen."),
                ),
                body("b"),
            )
            assertEquals(emptyList<TileAction>(), controls("b"))
            assertEquals(listOf("Saved host is missing. Choose a host/session."), body("c")!!.lines)
            // A held Tailscale login: its prompt and Sign in, which opens its link.
            compose.runOnUiThread {
                f.raw.signIns.value = mapOf(host().signInHost to "https://login.example")
            }
            frame()
            assertEquals("Tailscale sign-in needed", body("b")!!.title)
            tapControl(view!!, "b", TileAction.SIGN_IN)
            assertEquals(
                android.net.Uri.parse("https://login.example"),
                shadowOf(activity.get()).nextStartedActivity.data,
            )
            compose.runOnUiThread {
                f.raw.signIns.value = emptyMap()
                f.checkGate!!.complete(Unit)
            }
            until { state("a") is TerminalUiState.Live && state("b") is TerminalUiState.Live }
            assertNull(body("a"))
            assertEquals(emptyList<TileNotice>(), notices("a"))

            // Closed from Live: keeps its stale screen behind an overlay with Retry, Choose
            // session, and Hide. a's first tap retries it and focuses it; a retry meeting an
            // unknown key asks for a trust decision in its dialog, and Pin & connect connects.
            compose.runOnUiThread { aListener().onClosed(CloseReason.DETACHED) }
            until { state("a") is TerminalUiState.Closed }
            val closedBody = body("a")!!
            assertEquals("Terminal closed", closedBody.title)
            assertEquals("The tmux client detached.", closedBody.lines.first())
            assertTrue(closedBody.overlay)
            assertTrue(closedBody.headline)
            assertEquals(
                listOf(
                    TileButton(TileAction.RETRY, "Retry", primary = true),
                    TileButton(TileAction.CHOOSE_SESSION, "Choose session"),
                    TileButton(TileAction.HIDE_OVERLAY, "Hide"),
                ),
                closedBody.buttons,
            )
            val contact =
                HostKeyFirstContact(
                    "host",
                    22u,
                    "ssh-ed25519",
                    "SHA256:new",
                    "ssh-ed25519 AAAA",
                    emptyList(),
                )
            compose.runOnUiThread {
                f.raw.openFailures += TntmuxException.HostKeyUnknown(contact, RetryClass.NEEDS_USER)
            }
            tapControl(view!!, "a", TileAction.RETRY)
            assertEquals("a", f.repo.saved.focusedTileId)
            until { state("a") is TerminalUiState.TrustPrompt }
            assertEquals("Verifying host", body("a")!!.title)
            compose.onNodeWithText("Fingerprint: SHA256:new").assertIsDisplayed()
            compose.onNodeWithText("Pin & connect").performClick()
            until { state("a") is TerminalUiState.Live }
            assertEquals(listOf(contact), f.raw.accepted)
            compose.onNodeWithText("Pin & connect").assertDoesNotExist()

            // Reconnecting: over its stale frame, with Choose session (and Retry reconnect once it
            // fails).
            compose.runOnUiThread {
                f.checkGate = CompletableDeferred()
                aListener().onClosed(CloseReason.TRANSPORT_LOST)
            }
            until { state("a") is TerminalUiState.Reconnecting }
            assertEquals("Reconnecting terminal", body("a")!!.title)
            assertTrue(body("a")!!.overlay)
            assertEquals(TileAction.CHOOSE_SESSION, controls("a").first())
            tapControl(view!!, "a", TileAction.CHOOSE_SESSION)
            assertEquals("a", sheet())
            dismissSheet()
            compose.runOnUiThread { f.checkGate!!.complete(Unit) }
            until { state("a") is TerminalUiState.Live }

            // Sustained paused output: compact Throttled / Resume pill after Phase 1 settles.
            paused = true
            compose.runOnUiThread { aListener().onClosed(CloseReason.DETACHED) }
            until { state("a") is TerminalUiState.Closed }
            tapControl(view!!, "a", TileAction.RETRY)
            until { (state("a") as? TerminalUiState.Live)?.paused == true }
            paused = false
            compose.waitUntil(3_000) {
                idle(200)
                (state("a") as? TerminalUiState.Live)?.flowControl ==
                    com.tntmux.core.workspace.FlowControlStatus.THROTTLED
            }
            frame()
            assertEquals(
                listOf(
                    TileNotice(
                        "Throttled",
                        TileButton(TileAction.CONTINUE_OUTPUT, "Resume"),
                    ),
                ),
                notices("a"),
            )
            val connection = f.raw.connections.last { it.snapshots.first().sessionId == 42uL }
            val continuesBeforeTap = connection.continues.size
            tapControl(view!!, "a", TileAction.CONTINUE_OUTPUT)
            until { connection.continues.size > continuesBeforeTap }
            compose.runOnUiThread {
                val latest = connection.snapshots.first()
                connection.snapshots.clear()
                connection.snapshots.add(
                    latest.copy(
                        watermark = latest.watermark + 1u,
                        windows =
                            latest.windows.map { w ->
                                w.copy(panes = w.panes.map { it.copy(paused = false) })
                            },
                    ),
                )
                aListener().onResyncRequired(latestSequence = latest.watermark + 1u)
            }
            until { (state("a") as? TerminalUiState.Live)?.paused == false }
            assertEquals(emptyList<TileNotice>(), notices("a"))
            // A failed resize: its notice with Retry sizing.
            compose.runOnUiThread {
                connection.sizeFailure = IllegalStateException("tmux rejected")
                f.owner.stepText("a", bigger = true)
            }
            compose.waitUntil(3_000) {
                idle(250)
                f.owner.controller("a")!!.gridUpdate.value.error != null
            }
            frame()
            assertEquals(
                TileNotice(
                    "Sizing failed: tmux rejected",
                    TileButton(TileAction.RETRY_SIZING, "Retry sizing"),
                ),
                notices("a")!!.single { it.button?.action == TileAction.RETRY_SIZING },
            )
            compose.runOnUiThread { connection.sizeFailure = null }
            tapControl(view!!, "a", TileAction.RETRY_SIZING)
            compose.waitUntil(3_000) {
                idle(250)
                f.owner.controller("a")!!.gridUpdate.value == GridUpdateState()
            }

            // A window switch that fails says so at the top, covering the terminal there.
            fun covers() = compose.runOnUiThread {
                view!!.painted.tiles["a"]?.covers.orEmpty().size
            }
            val notes = covers()
            compose.runOnUiThread {
                f.repo.writeFailure =
                    java.io.IOException(
                        "Window selection could not be saved: the store refused the write",
                    )
                f.repo.gateOnWrite = f.repo.writes + 1
                f.repo.writeGate = CompletableDeferred()
                f.owner.switchWindow("a", 92u)
            }
            // While it runs, its tile's menu offers no tmux action.
            until { f.owner.controller("a")!!.windowSwitch.value.pending }
            compose.runOnUiThread {
                view!!.popups.menu = TileMenuAt("a", "a", PixelRect(0, 0, 40, 20), host().address)
            }
            compose.onNodeWithTag("Choose tmux window 92").assertIsNotEnabled()
            compose.runOnUiThread {
                view!!.popups.menu = null
                f.repo.writeGate!!.complete(Unit)
            }
            until { f.owner.controller("a")!!.windowSwitch.value.error != null }
            assertEquals(notes + 1, covers())
            compose.runOnUiThread { f.repo.writeFailure = null }
            // A pane back in its history: where, and Live, which returns it. A touch on that notice
            // isn't the terminal's.
            val pane = compose.runOnUiThread { view!!.tileHistoriesForTesting().keys.first() }
            compose.runOnUiThread {
                val engine = f.owner.controller("a")!!.frame.value!!.panes.first().engine
                engine.emulator.value!!.writeInput(
                    (1..100).joinToString("") { "\r\nline-$it" }.encodeToByteArray(),
                )
            }
            until {
                compose.runOnUiThread {
                    view!!.tileHistoriesForTesting().getValue(pane).maxScrollback >= 50
                }
            }
            compose.runOnUiThread { view!!.tileHistoriesForTesting().getValue(pane).scrollBy(5) }
            // (Still paused: the fake core never resumes output.)
            until { TileAction.LIVE in controls("a") }
            val live = compose.runOnUiThread {
                view!!
                    .painted
                    .tiles
                    .getValue("a")
                    .controls
                    .first { it.second.action == TileAction.LIVE }
                    .first
            }
            val (nx, ny) = live.left - 10f to live.top + live.height / 2f
            touchView(view!!, android.view.MotionEvent.ACTION_DOWN, Triple(0, nx, ny))
            idle(60)
            touchView(view!!, android.view.MotionEvent.ACTION_MOVE, Triple(0, nx, ny + 120f))
            idle(16)
            touchView(view!!, android.view.MotionEvent.ACTION_MOVE, Triple(0, nx, ny + 240f))
            touchView(view!!, android.view.MotionEvent.ACTION_UP, Triple(0, nx, ny + 240f))
            frame()
            assertEquals(
                "a drag on the notice isn't the terminal's",
                5,
                compose.runOnUiThread {
                    view!!.tileHistoriesForTesting().getValue(pane).scrollbackPosition
                },
            )
            tapControl(view!!, "a", TileAction.LIVE)
            until {
                compose.runOnUiThread {
                    view!!.tileHistoriesForTesting().getValue(pane).scrollbackPosition
                } == 0
            }
            frame()
            assertFalse(TileAction.LIVE in controls("a"))

            // A trust decision's Cancel declines it: unavailable, with its message, Retry, and
            // Choose session.
            compose.runOnUiThread { aListener().onClosed(CloseReason.DETACHED) }
            until { state("a") is TerminalUiState.Closed }
            compose.runOnUiThread {
                f.raw.openFailures += TntmuxException.HostKeyUnknown(contact, RetryClass.NEEDS_USER)
            }
            tapControl(view!!, "a", TileAction.RETRY)
            until { state("a") is TerminalUiState.TrustPrompt }
            compose.onNodeWithText("Cancel").performClick()
            until { state("a") is TerminalUiState.Failed }
            assertEquals(listOf(contact), f.raw.accepted)
            assertEquals("Terminal unavailable", body("a")!!.title)
            assertEquals(listOf(TileAction.RETRY, TileAction.CHOOSE_SESSION), controls("a"))
            tapControl(view!!, "a", TileAction.CHOOSE_SESSION)
            assertEquals("a", sheet())
            dismissSheet()

            // The workspace's error, and with notifications denied the banner, across the desktop's
            // bottom.
            compose.runOnUiThread {
                f.repo.writeFailure = java.io.IOException("unwritable")
                f.owner.clearFocus()
            }
            until { f.owner.state.value.error != null }
            fun alerts() = compose.runOnUiThread {
                view!!.scene.value.let { it.error to it.notificationsOff }
            }
            assertEquals(f.owner.state.value.error to false, alerts())
            compose.runOnUiThread {
                f.repo.writeFailure = null
                view!!.notificationsGranted = false
            }
            frame()
            assertTrue(alerts().second)
            assertEquals(
                activity.get().getString(UiR.string.notifications_off),
                compose.runOnUiThread {
                    (view!!.alertsStrip.getChildAt(1) as android.widget.TextView).text.toString()
                },
            )
            // Its tap turns them on (MainActivity's prompt or settings).
            var taps = 0
            compose.runOnUiThread {
                view!!.enableNotifications = { taps++ }
                assertTrue(view!!.alertsStrip.getChildAt(1).performClick())
            }
            assertEquals(1, taps)
            // Their strip sits at the desktop's bottom, which shrinks above it rather than hiding
            // rows under it; the strip lies
            // over the surface, which keeps its size.
            frame()
            assertEquals(
                View.VISIBLE,
                compose.runOnUiThread { view!!.alertsStrip.visibility },
            )
            assertEquals(
                600 - compose.runOnUiThread { view!!.alertsStrip.height },
                compose.runOnUiThread { view!!.scene.value.desktop.height },
            )
            assertEquals(600, compose.runOnUiThread { view!!.glView.height })
            compose.runOnUiThread { view!!.notificationsGranted = true }
            runBlocking { assertTrue(f.owner.focus("a").await()) }
            frame()
            assertEquals(null to false, alerts())
            frame()
            assertEquals(
                View.GONE,
                compose.runOnUiThread { view!!.alertsStrip.visibility },
            )
            assertEquals(600, compose.runOnUiThread { view!!.scene.value.desktop.height })
            assertEquals(600, compose.runOnUiThread { view!!.glView.height })
            // b, retried into a changed host key: the mismatch page, whose Host key settings opens
            // that host's.
            val bListener =
                f.raw.listeners[
                        f.raw.connections.indexOfLast { it.snapshots.first().sessionId == 43uL }]
            compose.runOnUiThread { bListener.onClosed(CloseReason.DETACHED) }
            until { state("b") is TerminalUiState.Closed }
            compose.runOnUiThread {
                f.raw.openFailures +=
                    TntmuxException.HostKeyMismatch(
                        "host",
                        22u,
                        "ssh-ed25519",
                        listOf("SHA256:old"),
                        "SHA256:new",
                        RetryClass.NEEDS_USER,
                    )
            }
            tapControl(view!!, "b", TileAction.RETRY)
            assertEquals("b", f.repo.saved.focusedTileId)
            until { state("b") is TerminalUiState.HardFail }
            assertEquals("Host key mismatch", body("b")!!.title)
            tapControl(view!!, "b", TileAction.HOST_SETTINGS)
            assertEquals("host keys ${host().id}", asked.last())

            // a's session gone (a reboot, a killed server): it says so, naming its host, and offers
            // Choose session and Close tile but no Retry; its menu lists none of its last windows;
            // Close tile removes only the tile.
            compose.runOnUiThread {
                f.raw.openFailures +=
                    TntmuxException.SessionNotFound("private detail", RetryClass.NEEDS_USER)
            }
            // (A manual Retry expedites a tile at most once a second.)
            skew += 1_000
            tapControl(view!!, "a", TileAction.RETRY)
            until { (state("a") as? TerminalUiState.Failed)?.gone == TargetLoss.SESSION }
            assertEquals(
                TileBody(
                    "Session gone",
                    listOf("Its tmux session on Host has ended."),
                    listOf(
                        TileButton(TileAction.CHOOSE_SESSION, "Reconnect…", primary = true),
                        TileButton(TileAction.CLOSE, "Close tile"),
                    ),
                ),
                body("a"),
            )
            compose.runOnUiThread {
                view!!.popups.menu = TileMenuAt("a", "a", PixelRect(0, 0, 40, 20), host().address)
            }
            compose.onNodeWithTag("Close tile a").assertExists()
            compose.onNodeWithTag("Choose tmux window 92").assertDoesNotExist()
            compose.onNodeWithTag("Commands a").assertIsNotEnabled()
            // Its menu's first item is Reconnect…, its sheet.
            compose.onNodeWithTag("Reconnect tile a").performClick()
            assertEquals("a", sheet())
            assertNull(compose.runOnUiThread { view!!.popups.menu })
            dismissSheet()
            tapControl(view!!, "a", TileAction.CLOSE)
            until { f.repo.saved.tiles.none { it.id == "a" } }
            assertEquals(setOf("b", "c"), f.repo.saved.tiles.map { it.id }.toSet())
            // Tile c, off screen by now, has a deleted saved host, so it picks a host and a session
            // on their routes.
            compose.runOnUiThread { view!!.popups.chooseTarget("c") }
            assertEquals("choose c", asked.last())
            assertNull(sheet())
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun goneTilesReconnectInPlaceFromTheirSheet() {
        // After a reboot a's and b's session is gone. The sheet lists what the host runs now and
        // reconnects them in
        // place, all at once by their names or one at a time; it says why a listing failed, leaves
        // for another host,
        // closes the tile, and closes with its tile or the desktop.
        val restarted = SessionTargetIdentity(456u, 200u, 201u)
        val saved =
            desktopCollection().let { c ->
                c.copy(
                    autoResume = false,
                    tiles =
                        c.tiles.map { tile ->
                            tile.copy(
                                sessionName = "work",
                                windowName = if (tile.id == "a") "build" else "edit",
                            )
                        },
                )
            }
        // The restarted server's session 0, work: build (@5, active) and edit (@6).
        val f =
            SavedWorkspaceFixture(
                saved,
                native = true,
                transformSnapshot = { screen ->
                    if (screen.sessionId != 0uL) screen
                    else
                        screen.copy(
                            sessionName = "work",
                            identity = restarted.toCore(),
                            windows =
                                listOf(5uL to "build", 6uL to "edit").map { (id, name) ->
                                    screen.windows
                                        .single()
                                        .copy(
                                            id = id,
                                            name = name,
                                            active = id == 5uL,
                                            panes =
                                                screen.windows.single().panes.map {
                                                    it.copy(id = 100uL + id)
                                                },
                                        )
                                },
                        )
                },
            )
        val work =
            SessionSummary(
                0u,
                "work",
                2u,
                0u,
                "now",
                restarted,
                WindowList(
                    listOf(
                        WindowSummary(5u, 0u, "build", true, "build"),
                        WindowSummary(6u, 1u, "edit", false, "edit"),
                    ),
                ),
                "work",
            )
        var listing = CompletableDeferred(Unit)
        var listFailure: Exception? = null
        val sessions = SessionService {
            listing.await()
            listFailure?.let { throw it }
            listOf(work)
        }
        var view: DesktopView? = null
        val asked = mutableListOf<String>()
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        fun until(condition: () -> Boolean) =
            compose.waitUntil(3_000) {
                frame()
                condition()
            }
        fun state(tile: String) = f.owner.controller(tile)?.state?.value
        fun sheet() = compose.runOnUiThread { view!!.popups.reconnecting }
        fun body(tile: String) = compose.runOnUiThread { view!!.scene.value.tiles[tile]?.body }
        fun bound(tile: String) =
            f.repo.saved.tiles
                .first { it.id == tile }
                .let { listOf(it.bounds, it.identity, it.sessionId, it.windowId) }
        fun chooseFromConnections(tile: String) {
            compose.runOnUiThread { view!!.popups.drawer.open = true }
            tileAction(tile, "Choose session")
            assertFalse(compose.runOnUiThread { view!!.popups.drawer.open })
            assertEquals(tile, sheet())
        }
        try {
            compose.runOnUiThread {
                repeat(2) {
                    f.raw.openFailures +=
                        TntmuxException.SessionNotFound("rebooted", RetryClass.NEEDS_USER)
                }
                f.owner.foregroundEntry(deliberate = false)
                view =
                    testDesktopView(
                            activity.get(),
                            f.owner,
                            reconnector = TileReconnector(f.owner, sessions, NoTargets, f.tasks),
                        )
                        .apply {
                            routes =
                                object : DesktopRoutes by noopDesktopRoutes {
                                    override fun chooseSession(tile: SavedTile) {
                                        asked += "choose ${tile.id}"
                                    }

                                    override fun chooseHost(tile: SavedTile) {
                                        asked += "host ${tile.id}"
                                    }
                                }
                        }
            }
            compose.waitUntil(3_000) { compose.runOnUiThread { f.owner.state.value.saved != null } }
            // Not yet attached, it hasn't read the hosts: Choose session picks one on the session
            // route, as before. A tile
            // that has gone meanwhile, nothing.
            compose.runOnUiThread {
                view!!.popups.chooseTarget("a")
                view!!.popups.chooseTarget("gone")
            }
            assertEquals(listOf("choose a"), asked)
            asked.clear()
            compose.runOnUiThread {
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(800, 600))
                        },
                    )
                view!!.shown = true
            }
            frame()
            tapControl(view!!, "a", TileAction.RESUME)
            until {
                state("a").lostTarget == TargetLoss.SESSION &&
                    state("b").lostTarget == TargetLoss.SESSION
            }
            val places = listOf("a", "b").associateWith { bound(it).take(1) }

            // a's Reconnect… opens its sheet: its title and what went, then the host's sessions
            // once listed.
            compose.runOnUiThread {
                listing = CompletableDeferred()
                listFailure = SessionListFailure(SessionFailureKind.CONNECTION)
            }
            tapControl(view!!, "a", TileAction.CHOOSE_SESSION)
            assertEquals("a", sheet())
            compose.onNodeWithText("Reconnect “build”").assertExists()
            compose.onNodeWithText("Host · session “work” is gone").assertExists()
            compose.onNodeWithText("Looking for sessions on Host…").assertExists()
            // A listing that fails says why; Try again lists again.
            compose.runOnUiThread { listing.complete(Unit) }
            compose.onNodeWithText(SessionFailureKind.CONNECTION.userMessage()).assertExists()
            compose.runOnUiThread { listFailure = null }
            compose.onNodeWithText("Try again").performClick()
            // Each gone tile's names match one window: one tap reconnects both, each in its place,
            // and the sheet closes.
            compose.onNodeWithTag("Reconnect work › build").assertExists()
            until {
                compose.runOnUiThread { view!!.popups.reconnectTiles.gone.keys } == setOf("a", "b")
            }
            compose.onNodeWithTag("Reconnect Reconnect all 2 tiles by name").performClick()
            until {
                state("a") is TerminalUiState.Live &&
                    state("b") is TerminalUiState.Live &&
                    sheet() == null
            }
            assertEquals(places.getValue("a") + listOf(restarted, 0uL, 5uL), bound("a"))
            assertEquals(places.getValue("b") + listOf(restarted, 0uL, 6uL), bound("b"))

            // Their session killed again, while they showed it: over each stale frame, Session
            // gone.
            compose.runOnUiThread {
                repeat(2) {
                    f.raw.openFailures +=
                        TntmuxException.SessionNotFound("killed", RetryClass.NEEDS_USER)
                }
                f.raw.listeners.takeLast(2).forEach { it.onClosed(CloseReason.TRANSPORT_LOST) }
            }
            until {
                state("a").lostTarget == TargetLoss.SESSION &&
                    state("b").lostTarget == TargetLoss.SESSION
            }
            assertEquals("Session gone", body("a")!!.title)
            assertTrue(body("a")!!.overlay)
            assertTrue(body("a")!!.lines.last().startsWith("Last updated "))
            // b's tile menu offers Reconnect… first. Its own window still runs (tmux said otherwise
            // a moment ago): the Reattach row, which rebinds it in place.
            compose.runOnUiThread {
                view!!.popups.menu =
                    TileMenuAt("b", "edit", PixelRect(0, 0, 40, 20), host().address)
            }
            compose.onNodeWithTag("Reconnect tile b").performClick()
            assertEquals("b", sheet())
            compose.onNodeWithText("This tile's").assertExists()
            compose.onNodeWithTag("Reconnect Reattach to work › edit").performClick()
            until { state("b") is TerminalUiState.Live && sheet() == null }
            assertEquals(places.getValue("b") + listOf(restarted, 0uL, 6uL), bound("b"))

            // From Connections: a's sheet, where Another host… leaves for the host chooser and
            // Close tile closes it.
            chooseFromConnections("a")
            compose.onNodeWithText("In “edit”").assertExists()
            compose.onNodeWithText("Another host…").performClick()
            assertEquals(listOf("host a"), asked)
            assertNull(sheet())
            chooseFromConnections("a")
            compose.onNodeWithText("Close tile").performClick()
            until { f.repo.saved.tiles.none { it.id == "a" } && sheet() == null }
            // A sheet closes as the desktop hides, and with its tile.
            chooseFromConnections("b")
            compose.runOnUiThread { view!!.shown = false }
            assertNull(sheet())
            compose.runOnUiThread { view!!.shown = true }
            chooseFromConnections("b")
            compose.runOnUiThread { f.owner.closeTile("b") }
            until { f.repo.saved.tiles.isEmpty() && sheet() == null }
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aClosedTilesRetryAndItsSheetOfferTheHostsHeldTailscaleSignIn() {
        // A host rebooted behind a Tailscale check-mode login, and its tile closed when tmux
        // exited. Retry shows its
        // attempt at once; while the host check waits on the held login, the tile (with Choose
        // session, its way out),
        // its Connections row and its reconnect sheet offer the sign-in. Signed in, the tile finds
        // its session gone and
        // the sheet lists what the host runs now. At zoom 2 on an 800 by 600 desktop, its bodies
        // fit.
        val f =
            SavedWorkspaceFixture(
                desktopCollection()
                    .copy(
                        autoResume = false,
                        viewport = DesktopViewport(0f, 0f, 2f),
                    ),
            )
        val link = "https://login.tailscale.com/a/held"
        val listing = CompletableDeferred<Unit>()
        val sessions = SessionService {
            listing.await()
            emptyList()
        }
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        fun until(condition: () -> Boolean) =
            compose.waitUntil(3_000) {
                frame()
                condition()
            }
        fun state(tile: String) = f.owner.controller(tile)?.state?.value
        fun body(tile: String) = compose.runOnUiThread { view!!.scene.value.tiles[tile]?.body }
        fun sheet() = compose.runOnUiThread { view!!.popups.reconnecting }
        try {
            compose.runOnUiThread {
                f.owner.foregroundEntry(deliberate = false)
                view =
                    testDesktopView(
                            activity.get(),
                            f.owner,
                            reconnector = TileReconnector(f.owner, sessions, NoTargets, f.tasks),
                        )
                        .apply {
                            routes = noopDesktopRoutes
                        }
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(800, 600))
                        },
                    )
                view!!.shown = true
            }
            frame()
            tapControl(view!!, "a", TileAction.RESUME)
            until { state("a") is TerminalUiState.Live }
            // tmux exits with the reboot: closed, which nothing retries by itself.
            compose.runOnUiThread {
                f.raw.listeners[
                        f.raw.connections.indexOfLast { it.snapshots.first().sessionId == 42uL }]
                    .onClosed(CloseReason.REMOTE_EXIT)
            }
            until { state("a") is TerminalUiState.Closed }
            // Retry shows its attempt at once; its host check then waits on the held login, which
            // the tile offers, with a way out.
            compose.runOnUiThread { f.checkGate = CompletableDeferred() }
            tapControl(view!!, "a", TileAction.RETRY)
            assertEquals(TerminalUiState.Attaching, state("a"))
            compose.runOnUiThread { f.raw.signIns.value = mapOf(host().signInHost to link) }
            until { body("a")?.title == "Tailscale sign-in needed" }
            assertEquals(
                TileBody(
                    "Tailscale sign-in needed",
                    emptyList(),
                    listOf(TileButton(TileAction.CHOOSE_SESSION, "Choose session")),
                    signIn = link,
                ),
                body("a"),
            )
            tapControl(view!!, "a", TileAction.SIGN_IN)
            assertEquals(
                android.net.Uri.parse(link),
                shadowOf(activity.get()).nextStartedActivity.data,
            )
            // Its drawer Open tiles row says so too.
            compose.runOnUiThread { view!!.popups.drawer.open = true }
            compose.onNodeWithTag("Tile a: Tailscale sign-in needed").assertExists()
            compose.runOnUiThread { view!!.popups.drawer.open = false }
            until { compose.runOnUiThread { !view!!.popups.open } }
            // Its sheet's listing waits on the same login, and offers it.
            tapControl(view!!, "a", TileAction.CHOOSE_SESSION)
            assertEquals("a", sheet())
            compose.onNodeWithText("Looking for sessions on Host…").assertExists()
            compose.onNodeWithText(activity.get().resources.signInMessage(link)).assertIsDisplayed()
            // Signed in: the check passes, the tile finds its session gone, and the sheet lists
            // what runs now.
            compose.runOnUiThread {
                f.raw.signIns.value = emptyMap()
                f.raw.openFailures +=
                    TntmuxException.SessionNotFound("rebooted", RetryClass.NEEDS_USER)
                f.checkGate!!.complete(Unit)
                listing.complete(Unit)
            }
            until { state("a").lostTarget == TargetLoss.SESSION }
            compose.onNodeWithText("No tmux sessions are running.").assertExists()
            compose.onNodeWithText("Sign in").assertDoesNotExist()
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun hidingAndShowingDisconnectedOverlayRevealsScrollableStaleTerminalWithoutRemoteInput() {
        val f =
            SavedWorkspaceFixture(
                desktopCollection().copy(viewport = DesktopViewport(0f, 0f, 2f)),
                native = true,
            )
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }
        fun state(id: String) = compose.runOnUiThread { f.owner.controller(id)?.state?.value }
        fun body(id: String) = compose.runOnUiThread { view!!.scene.value.tiles[id]?.body }
        fun notices(id: String) = compose.runOnUiThread {
            view!!.scene.value.tiles[id]?.notices.orEmpty()
        }
        fun aListener() =
            f.raw.listeners[
                    f.raw.connections.indexOfLast { it.snapshots.first().sessionId == 42uL }]
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(view, android.widget.FrameLayout.LayoutParams(800, 600))
                f.owner.foregroundEntry(deliberate = false)
                view!!.shown = true
            }
            frame()
            tapControl(view!!, "a", TileAction.RESUME)
            compose.waitUntil(3_000) {
                frame()
                state("a") is TerminalUiState.Live
            }
            // Write enough lines to populate local scrollback, then disconnect tile a.
            val engine = compose.runOnUiThread {
                f.owner.controller("a")!!.frame.value!!.panes.single().engine
            }
            runBlocking {
                val lines =
                    (1..100).joinToString("\r\n") { "cached word line $it cached word line $it" }
                engine.writeOutput(lines.encodeToByteArray())
            }
            compose.waitUntil(3_000) {
                frame()
                compose.runOnUiThread {
                    view!!.tileHistoriesForTesting().getValue(7uL).maxScrollback >= 50
                }
            }
            compose.runOnUiThread {
                f.checkGate = CompletableDeferred()
                aListener().onClosed(CloseReason.TRANSPORT_LOST)
            }
            compose.waitUntil(2_000) {
                frame()
                state("a") is TerminalUiState.Reconnecting
            }
            assertTrue(body("a")!!.overlay)
            assertTrue(notices("a").isEmpty())

            // Tap Hide on the reconnect overlay: overlay hides, compact notice with Show appears,
            // and the retained terminal is locally scrollable with a Bottom pill (no remote input).
            tapControl(view!!, "a", TileAction.HIDE_OVERLAY)
            frame()
            assertNull("Overlay is hidden after tapping Hide", body("a"))
            assertEquals(TileAction.SHOW_OVERLAY, notices("a").single().button?.action)
            assertFalse(compose.runOnUiThread { view!!.scene.value.tiles.getValue("a").takesInput })
            assertTrue(
                compose.runOnUiThread {
                    view!!.scene.value.tiles.getValue("a").allowsLocalInspect
                },
            )
            // Scroll back via touch on the stale tile; Bottom appears cleanly below the compact
            // Show notice (no overlap) and tapping Bottom returns to the bottom of the buffer.
            val pane = compose.runOnUiThread { view!!.terminalPanes().single() }
            val showRect = compose.runOnUiThread {
                view!!
                    .painted
                    .tiles
                    .getValue("a")
                    .controls
                    .first { it.second.action == TileAction.SHOW_OVERLAY }
                    .first
            }
            val dragX = pane.left + pane.columns * pane.cellWidth / 2f
            val noticeBottom = (showRect.top + showRect.height + 8).toFloat()
            val paneBottom = pane.top + pane.rows * pane.cellHeight
            val dragStartY =
                ((noticeBottom + paneBottom) / 2f).coerceIn(noticeBottom, paneBottom - 4f)
            touchView(view!!, android.view.MotionEvent.ACTION_DOWN, Triple(0, dragX, dragStartY))
            idle(60)
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_MOVE,
                Triple(0, dragX, dragStartY + 20f),
            )
            idle(16)
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_MOVE,
                Triple(0, dragX, dragStartY + 100f),
            )
            touchView(
                view!!,
                android.view.MotionEvent.ACTION_UP,
                Triple(0, dragX, dragStartY + 100f),
            )
            compose.waitUntil(2_000) {
                frame()
                compose.runOnUiThread {
                    view!!.tileHistoriesForTesting().getValue(7uL).scrollbackPosition > 0 &&
                        view!!.painted.tiles.getValue("a").texts.any {
                            it.control?.action == TileAction.LIVE && it.text == "Bottom"
                        } &&
                        view!!.painted.tiles.getValue("a").controls.any {
                            it.second.action == TileAction.LIVE
                        }
                }
            }
            val bottomRect = compose.runOnUiThread {
                view!!
                    .painted
                    .tiles
                    .getValue("a")
                    .controls
                    .first { it.second.action == TileAction.LIVE }
                    .first
            }
            assertTrue(
                "Bottom pill sits below the compact disconnected notice without overlapping Show",
                bottomRect.top >= showRect.top + showRect.height,
            )
            tapControl(view!!, "a", TileAction.LIVE)
            frame()
            assertEquals(
                0,
                compose.runOnUiThread {
                    view!!.tileHistoriesForTesting().getValue(7uL).scrollbackPosition
                },
            )

            // Double-tapping a word on the dismissed stale tile selects it locally without remote
            // focusPane, and the SelectionBar shows Copy while omitting Paste (top-level and
            // overflow).
            val tapX = maxOf(36f, dragX)
            val tapY = dragStartY
            tap(view!!, tapX, tapY)
            idle(100)
            tap(view!!, tapX, tapY)
            compose.waitUntil(2_000) {
                frame()
                compose.runOnUiThread { view!!.popups.selection != null }
            }
            assertFalse(compose.runOnUiThread { view!!.popups.selection!!.canPaste })
            compose.onNodeWithContentDescription("Copy").assertIsDisplayed()
            compose.onNodeWithContentDescription("Paste").assertDoesNotExist()
            compose.onNodeWithContentDescription("More options").performClick()
            compose.onNodeWithText("Select All").assertIsDisplayed()
            compose.onNodeWithText("Paste").assertDoesNotExist()
            compose.onNodeWithText("Select All").performClick()
            frame()
            // Clear selection by tapping on the stale tile body.
            tap(view!!, tapX, tapY)
            frame()
            assertNull(compose.runOnUiThread { view!!.popups.selection })

            // Tap Show on the compact notice to restore the reconnect overlay.
            tapControl(view!!, "a", TileAction.SHOW_OVERLAY)
            frame()
            assertTrue(body("a")!!.overlay)
            assertTrue(notices("a").isEmpty())

            // Hide again, then let tile a reconnect Live and disconnect a second time: the new
            // disconnect epoch must automatically re-show the overlay instead of staying hidden.
            tapControl(view!!, "a", TileAction.HIDE_OVERLAY)
            frame()
            assertNull(body("a"))
            compose.runOnUiThread { f.checkGate!!.complete(Unit) }
            compose.waitUntil(3_000) {
                frame()
                state("a") is TerminalUiState.Live
            }
            compose.runOnUiThread {
                f.checkGate = CompletableDeferred()
                aListener().onClosed(CloseReason.TRANSPORT_LOST)
            }
            compose.waitUntil(2_000) {
                frame()
                state("a") is TerminalUiState.Reconnecting
            }
            assertTrue("New disconnect epoch restores overlay automatically", body("a")!!.overlay)
            compose.runOnUiThread { f.checkGate!!.complete(Unit) }
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    /**
     * A tap on the middle of [tile]'s body control for [action], where [view] painted it, then a
     * frame.
     */
    private fun tapControl(view: DesktopView, tile: String, action: TileAction) {
        val rect = compose.runOnUiThread {
            view.painted.tiles.getValue(tile).controls.first { it.second.action == action }.first
        }
        tap(view, rect.left + rect.width / 2f, rect.top + rect.height / 2f)
        idle(16)
    }
}
