package com.tntmux.feature.desktop

import android.graphics.Insets
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.height
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.width
import androidx.compose.ui.unit.dp
import com.tntmux.core.connections.TerminalWindow
import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.ExtraKeyCatalog
import com.tntmux.core.input.MacroKey
import com.tntmux.core.input.ModifierLatch
import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SHORTCUT_SHIFT
import com.tntmux.core.input.SavedKeyBinding
import com.tntmux.core.input.SavedMacro
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.model.MAX_TILE_LABEL
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.SessionBarColor
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.testing.FakeConnection
import com.tntmux.core.testing.FakePaneSwaps
import com.tntmux.core.testing.FakeTileOwner
import com.tntmux.core.testing.NoTileEnergy
import com.tntmux.core.testing.TerminalFixture
import com.tntmux.core.testing.host
import com.tntmux.core.testing.tileTarget
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalEngineFactory
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.TerminalWindowFrame
import com.tntmux.core.workspace.TmuxManage
import com.tntmux.core.workspace.TmuxManageKind
import com.tntmux.core.workspace.labelOf
import com.tntmux.core.workspace.manage
import com.tntmux.core.workspace.tmuxManage
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.RejectionReason
import com.tntmux.ffi.RetryClass
import com.tntmux.programs.Programs
import com.tntmux.terminal.termlib.softKeyboardShowsForTesting
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class DesktopPopupActionsTest : DesktopComposeHostTest() {
    @Test
    fun anOfflineTileIsTitledByItsRememberedNamesOrItsHostAlone() {
        // The desktop's chrome titles (tileNames) with no live values: the window and session names
        // chosen last, or
        // the host alone when none are remembered.
        val (a, b) = desktopCollection().tiles
        val saved =
            desktopCollection()
                .copy(
                    tiles =
                        listOf(
                            a.copy(sessionName = "work", windowName = "editor"),
                            b.copy(sessionName = null, windowName = null),
                        ),
                )
        val names = tileNames(saved, null, "Saved host") { null }
        assertEquals(
            TileNames("editor", "work", "Saved host", "Saved host"),
            names.getValue(a.id),
        )
        assertEquals(TileNames("Saved host", "", "", "Saved host"), names.getValue(b.id))
    }

    @Test
    fun aResumedTerminalLogsHowLongItTookToGoLiveAgain() {
        // TerminalController's own reporter (Robolectric's Log; the direct tier's tests pass their
        // own).
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        val f = TerminalFixture(dispatcher)
        val controller =
            TerminalController(
                host(),
                42u,
                tileTarget(identity = f.identity),
                FakeTileOwner(),
                NoTileEnergy,
                f.service,
                TerminalEngineFactory { input ->
                    f.engine.onInput = input
                    f.engine
                },
                Programs.all,
                f.scope,
                dispatcher,
                { f.wallTime },
                { f.monotonicTime },
                detachDispatcher = dispatcher,
            )
        controller.start()
        f.recover(controller)
        f.runCurrent()
        f.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        f.runCurrent()
        val gate = CompletableDeferred<Unit>()
        f.service.openGate = gate
        f.monotonicTime = 100
        f.recover(controller)
        f.runCurrent()
        f.monotonicTime = 250
        gate.complete(Unit)
        f.runCurrent()
        assertEquals(TerminalUiState.Live("remote", 7u, false), controller.state.value)
        assertEquals(
            listOf("fresh-live duration_ms=150"),
            org.robolectric.shadows.ShadowLog.getLogsForTag("TntmuxLifecycle").map { it.msg },
        )
        f.close(controller)
    }

    @Test
    fun theTmuxRenameDialogTakesANameAsTmuxWouldAndSendsItAsGiven() {
        // A rename's dialog, prefilled with what tmux shows, checks the name as the core would and
        // sends it as given.
        val f = SavedWorkspaceFixture(desktopCollection())
        val manage = mutableStateOf<TmuxManage?>(null)
        fun edits() = compose.runOnUiThread {
            f.raw.connections
                .first { it.snapshots.first().sessionId == 42uL }
                .swaps
                .tmuxEdits
                .toList()
        }
        val name = compose.onNodeWithTag("tmux name")
        try {
            onMain {
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            // Presented, as a desktop presents it.
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.owner.controller("a") != null
            }
            onMain { f.owner.controller("a")!!.showPresentation(manage) }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.owner.controller("a")?.state?.value is TerminalUiState.Live
            }
            val a = f.owner.controller("a")!!
            val window = onMain { a.windows.value.first { it.id == a.frame.value!!.id }.name }
            onMain { manage.value = tmuxManage("a", TmuxManageKind.RENAME_WINDOW, a) }
            content {
                MaterialTheme {
                    manage.value?.let { TmuxManageDialog(f.owner, it, 1) { manage.value = null } }
                }
            }
            name.assertTextContains(window)
            compose.onNodeWithText("tmux keeps the name as given.").assertExists()
            // Unchanged is a rename too: it turns tmux's automatic renaming off.
            compose.onNodeWithText("Rename").assertIsEnabled()
            name.performTextReplacement(" lead")
            compose.onNodeWithText("No spaces at the start or end.").assertExists()
            compose.onNodeWithText("Rename").assertIsNotEnabled()
            name.performTextReplacement("it's #1")
            compose.onNodeWithText("Rename").performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                edits() == listOf("rename-window 2 it's #1")
            }
            name.assertDoesNotExist()
            // A session's has its own rules; a refusal says why and keeps the dialog.
            compose.runOnIdle { manage.value = tmuxManage("a", TmuxManageKind.RENAME_SESSION, a) }
            compose.onNodeWithText("Rename session").assertExists()
            name.assertTextContains(
                (compose.runOnIdle { a.state.value } as TerminalUiState.Live).sessionName,
            )
            name.performTextReplacement("a:b")
            compose.onNodeWithText("A session name can't hold : or .").assertExists()
            name.performTextReplacement("box")
            compose.runOnIdle {
                f.raw.connections.first { it.snapshots.first().sessionId == 42uL }.swaps.failure =
                    com.tntmux.ffi.TntmuxException.Rejected(
                        RejectionReason.COMMAND_REJECTED,
                        RetryClass.FATAL,
                        null,
                    )
            }
            compose.onNodeWithText("Rename").performClick()
            compose.onNodeWithText("tmux didn't take the change.").assertExists()
            compose.runOnIdle {
                f.raw.connections.first { it.snapshots.first().sessionId == 42uL }.swaps.failure =
                    null
            }
            compose.onNodeWithText("Rename").performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                edits().last() == "rename-session box"
            }
            name.assertDoesNotExist()
            // A tile with no live connection says so.
            compose.runOnIdle {
                manage.value = TmuxManage("gone", TmuxManageKind.RENAME_WINDOW, "x", 2u, 7u)
            }
            name.performTextReplacement("y")
            compose.onNodeWithText("Rename").performClick()
            compose.onNodeWithText("Connect this tile first.").assertExists()
            compose.onNodeWithText("Cancel").performClick()
            name.assertDoesNotExist()
        } finally {
            compose.runOnIdle {
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun theTileMenuKillsTmuxTargetsAndClosesTheTilesAKillEnded() {
        // See docs/behavior/storage-and-hosts.md#renames-and-kills.
        // A tile menu renames tmux's window or session and kills its focused pane, window, or
        // session, asking first, then closes the tiles that showed what it killed. (Over the
        // desktop a text field's dialog never lets Robolectric's Compose idle, so the rename
        // dialog's typing is theTmuxRenameDialog….) Tiles a (window 2, panes 7 and 77) and c
        // (window 92) show session 42 ("main"); b shows session 43.
        val saved =
            desktopCollection().let { c ->
                c.copy(
                    tiles =
                        c.tiles.map { it.copy(sessionName = "main") } +
                            c.tiles[0].copy(
                                id = "c",
                                windowId = 92u,
                                paneId = 109u,
                                sessionName = "main",
                                bounds = TileRect(0f, 250f, 160f, 120f),
                            ) +
                            // (d's host is gone from the catalog: it never connects, and the page
                            // keeps a tile.)
                            c.tiles[1].copy(
                                id = "d",
                                hostId = alpha.id,
                                hostFingerprint = alpha.connectionFingerprint(),
                                sessionId = 44u,
                                windowId = 9u,
                                bounds = TileRect(220f, 250f, 160f, 120f),
                            ),
                )
            }
        val f =
            SavedWorkspaceFixture(
                saved,
                native = true,
                transformSnapshot = { screen ->
                    if (screen.sessionId != 42uL) screen
                    else {
                        val window = screen.windows.single()
                        val pane = window.panes.single()
                        screen.copy(
                            sessionName = "main",
                            windows =
                                listOf(
                                    window.copy(
                                        name = "Editor",
                                        layoutToken = "split",
                                        width = 80u,
                                        height = 24u,
                                        panes =
                                            listOf(
                                                pane.copy(width = 39u),
                                                pane.copy(id = 77u, x = 40u, width = 40u),
                                            ),
                                    ),
                                    window.copy(
                                        id = 92u,
                                        name = "Build shell",
                                        active = false,
                                        panes = listOf(pane.copy(id = 109u)),
                                    ),
                                ),
                        )
                    }
                },
            )
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }
        fun saved() = f.owner.state.value.saved!!
        // Each tile's own connection's edits (a and c each have one to session 42).
        val swaps = mutableMapOf<String, FakePaneSwaps>()
        fun edits(tile: String) = compose.runOnUiThread { swaps.getValue(tile).tmuxEdits.toList() }
        // A frame after each step, as the desktop draws (the dialogs wait for one).
        fun menu(tile: String, kind: TmuxManageKind) {
            compose.runOnUiThread {
                view!!.popups.menu = TileMenuAt(tile, tile, PixelRect(0, 0, 40, 20), "host")
            }
            frame()
            compose.onNodeWithTag("${activity.get().getString(kind.labelId)} $tile").performClick()
            frame()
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
                listOf("a", "b", "c").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            compose.runOnUiThread {
                listOf("a", "b", "c").forEach {
                    swaps[it] = (f.owner.controller(it)!!.liveConnection as FakeConnection).swaps
                }
            }
            // The menu's renames open their dialog on what tmux shows now (the dialog itself:
            // theTmuxRenameDialog…).
            menu("a", TmuxManageKind.RENAME_WINDOW)
            assertEquals("Editor", compose.runOnUiThread { view!!.popups.manage!!.target })
            compose.runOnUiThread { view!!.popups.manage = null }
            menu("a", TmuxManageKind.RENAME_SESSION)
            assertEquals("main", compose.runOnUiThread { view!!.popups.manage!!.target })
            compose.runOnUiThread { view!!.popups.manage = null }
            frame()
            // Kill pane… asks first: `Cancel` sends nothing. Killing a's pane 7 leaves its window
            // pane 77, and the tile stays.
            menu("a", TmuxManageKind.KILL_PANE)
            compose.onNodeWithText("Kill this pane?").assertExists()
            compose.onNodeWithText("Cancel").performClick()
            assertTrue(edits("a").isEmpty())
            menu("a", TmuxManageKind.KILL_PANE)
            compose.onNodeWithText("Kill").performClick()
            compose.waitUntil(2_000) {
                frame()
                edits("a") == listOf("kill-pane 7")
            }
            frame()
            assertTrue(saved().tiles.any { it.id == "a" })
            // A refused Kill window… says why and closes nothing.
            compose.runOnUiThread {
                swaps.getValue("c").failure =
                    com.tntmux.ffi.TntmuxException.Rejected(
                        RejectionReason.COMMAND_REJECTED,
                        RetryClass.FATAL,
                        null,
                    )
            }
            menu("c", TmuxManageKind.KILL_WINDOW)
            compose.onNodeWithText("Kill window “Build shell”?").assertExists()
            compose.onNodeWithText("Kill").performClick()
            frame()
            compose.onNodeWithText("tmux didn't take the change.").assertExists()
            assertTrue(saved().tiles.any { it.id == "c" })
            compose.onNodeWithText("Cancel").performClick()
            compose.runOnUiThread { swaps.getValue("c").failure = null }
            // A killed window closes its tile.
            menu("c", TmuxManageKind.KILL_WINDOW)
            compose.onNodeWithText("Kill").performClick()
            compose.waitUntil(2_000) {
                frame()
                saved().tiles.none { it.id == "c" }
            }
            assertEquals("kill-window 92", edits("c").last())
            // A killed session closes every tile that showed it, a now; b's session is untouched.
            menu("a", TmuxManageKind.KILL_SESSION)
            compose.onNodeWithText("Kill session “main”?").assertExists()
            compose
                .onNodeWithText(
                    "Every window and program in it ends, and its tile closes. This can't be undone.",
                )
                .assertExists()
            compose.onNodeWithText("Kill").performClick()
            compose.waitUntil(2_000) {
                frame()
                saved().tiles.map { it.id } == listOf("b", "d")
            }
            assertEquals("kill-session", edits("a").last())
            assertTrue(edits("b").isEmpty())
            // A window's last pane goes with its window, and its tile closes.
            menu("b", TmuxManageKind.KILL_PANE)
            compose.onNodeWithText("Kill").performClick()
            compose.waitUntil(2_000) {
                frame()
                saved().tiles.map { it.id } == listOf("d")
            }
            assertEquals(listOf("kill-pane 8"), edits("b"))
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun theCommandPaletteFindsCommandsByTheirWordsAndRunsTheChosenOne() {
        // The tile menu's searchable list of commands, each with its shortcut; a chosen one runs
        // and the palette closes.
        val chosen = mutableListOf<String>()
        val shown = mutableStateOf(true)
        val live = mutableStateOf(true)
        val shortcuts =
            listOf(
                SavedKeyBinding(
                    android.view.KeyEvent.KEYCODE_N,
                    SHORTCUT_CTRL or SHORTCUT_SHIFT,
                    "next_tile",
                ),
            )
        val search = compose.onNodeWithTag("Command search")
        content {
            MaterialTheme {
                if (shown.value)
                    CommandPalette(
                        shortcuts,
                        live.value,
                        onCommand = {
                            chosen += activity.get().resources.commandLabel(it)
                            shown.value = false
                        },
                    ) {
                        shown.value = false
                    }
            }
        }
        // Its search takes the keys at once.
        search.assertIsFocused()
        compose.onNodeWithTag("Command Next tile").assertExists()
        compose.onNodeWithText("Ctrl+Shift+N").assertExists()
        compose.onNodeWithTag("Command Command palette").assertDoesNotExist()
        search.performTextReplacement("kill win")
        compose.onNodeWithTag("Command Next tile").assertDoesNotExist()
        compose.onNodeWithTag("Command Kill window…").performClick()
        compose.runOnIdle {
            assertEquals(listOf("Kill window…"), chosen)
            assertFalse(shown.value)
        }
        // Enter runs the first match.
        compose.runOnIdle { shown.value = true }
        search.performTextReplacement("zoom")
        search.performImeAction()
        compose.runOnIdle {
            assertEquals("Zoom the pane, or unzoom it", chosen.last())
            assertFalse(shown.value)
        }
        // Without a live focused tile, the empty search says why rather than that nothing matched,
        // and Enter runs nothing when a query matches nothing.
        compose.runOnIdle {
            shown.value = true
            live.value = false
        }
        search.performTextReplacement("")
        compose.onNodeWithText("Focus a connected tile to see its commands.").assertExists()
        compose.onNodeWithText("No command matches.").assertDoesNotExist()
        search.performTextReplacement("kill")
        compose.onNodeWithText("No command matches.").assertExists()
        search.performImeAction()
        compose.onNodeWithText("Close").performClick()
        compose.runOnIdle {
            assertFalse(shown.value)
            assertEquals(2, chosen.size)
        }
    }

    @Test
    fun tileMenuItemsAndTheLabelDialogActOnceAndWaitForTheirSave() {
        // The title chip's menu items and Label tile…, as the desktop's popups show them.
        val f = SavedWorkspaceFixture(desktopCollection().copy(autoResume = false))
        val choosable = mutableStateOf(false)
        val commands = mutableStateOf(false)
        val labeling = mutableStateOf<String?>(null)
        val calls = mutableListOf<String>()
        try {
            onMain { f.owner.foregroundEntry(deliberate = false) }
            content {
                MaterialTheme {
                    Column {
                        TileMenuItems(
                            "a",
                            "Editor — Host",
                            listOf(TerminalWindow(2u, "editor"), TerminalWindow(5u, "logs")),
                            2u,
                            "host",
                            choosable.value,
                            { calls += "done" },
                            { calls += "window $it" },
                            { calls += "new window" },
                            { calls += "commands" },
                            { calls += "bigger $it" },
                            { labeling.value = "a" },
                            { calls += "manage $it" },
                            { calls += "close" },
                            commands.value,
                        )
                        labeling.value?.let { id ->
                            TileLabelDialog(f.owner, id, "old") { labeling.value = null }
                        }
                    }
                }
            }
            // Windows, text steps, renames and kills wait while the tile can't switch; Label and
            // Close don't.
            compose.onNodeWithTag("Choose tmux window 5").assertIsNotEnabled()
            compose.onNodeWithTag("New window a").assertIsNotEnabled()
            compose.onNodeWithTag("Commands a").assertIsNotEnabled()
            compose.onNodeWithTag("Bigger text a").assertIsNotEnabled()
            compose.onNodeWithTag("Kill window… a").assertIsNotEnabled()
            // Commands… also needs its own flag (no pane edit under way).
            compose.runOnIdle { commands.value = true }
            compose.onNodeWithTag("Commands a").assertIsNotEnabled()
            compose.runOnIdle {
                choosable.value = true
                commands.value = false
            }
            compose.onNodeWithTag("Commands a").assertIsNotEnabled()
            compose.runOnIdle { commands.value = true }
            compose.onNodeWithTag("Choose tmux window 5").performClick()
            compose.onNodeWithTag("New window a").performClick()
            compose.onNodeWithTag("Commands a").assertTextContains("Commands…").performClick()
            // A text step leaves the menu open for the next.
            compose.onNodeWithTag("Bigger text a").performClick()
            compose.onNodeWithTag("Bigger text a").performClick()
            compose.onNodeWithTag("Smaller text a").performClick()
            compose.onNodeWithTag("Kill window… a").performClick()
            compose.onNodeWithContentDescription("Close Editor — Host").performClick()
            compose.runOnIdle {
                assertEquals(
                    listOf(
                        "done",
                        "window 5",
                        "done",
                        "new window",
                        "done",
                        "commands",
                        "bigger true",
                        "bigger true",
                        "bigger false",
                        "done",
                        "manage KILL_WINDOW",
                        "done",
                        "close",
                    ),
                    calls,
                )
            }
            compose.onNodeWithTag("Label tile a").performClick()
            compose.onNodeWithTag("Tile label").assertTextContains("old")
            compose
                .onNodeWithTag("Tile label")
                .performTextReplacement("x".repeat(MAX_TILE_LABEL + 1))
            compose.onNodeWithText("Use at most $MAX_TILE_LABEL characters.").assertIsDisplayed()
            compose.onNodeWithText("Save").assertIsNotEnabled()
            compose.onNodeWithTag("Tile label").performTextReplacement("logs")
            // One save at a time; a failure keeps the dialog and says so.
            compose.runOnIdle {
                f.repo.gateOnWrite = f.repo.writes + 1
                f.repo.writeGate = CompletableDeferred()
                f.repo.writeFailure = java.io.IOException("Label disk full")
            }
            compose.onNodeWithText("Save").performClick()
            compose.onNodeWithText("Save").assertIsNotEnabled()
            compose.onNodeWithText("Cancel").assertIsNotEnabled()
            compose.runOnIdle { f.repo.writeGate!!.complete(Unit) }
            compose.onNodeWithText("The label could not be saved. Retry.").assertIsDisplayed()
            compose.runOnIdle {
                f.repo.writeFailure = null
                assertNull(f.repo.saved.labelOf("a"))
            }
            compose.onNodeWithText("Save").performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                labeling.value == null
            }
            compose.runOnIdle { assertEquals("logs", f.repo.saved.labelOf("a")) }
        } finally {
            compose.runOnIdle {
                f.repo.writeGate?.complete(Unit)
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun theTitleBarColorDialogSavesEachLevelChangedAndNoneGoesBackToTheNext() {
        // The tile menu's Title bar color…, as the desktop's popups show it.
        val f =
            SavedWorkspaceFixture(
                desktopCollection().let { saved ->
                    saved.copy(
                        autoResume = false,
                        tiles = saved.tiles.map { it.copy(sessionName = "dev") },
                    )
                },
            )
        val coloring = mutableStateOf<String?>(null)
        val calls = mutableListOf<String>()
        fun row(label: String) = compose.onNode(hasText(label) and isSelectable())
        try {
            onMain { f.owner.foregroundEntry(deliberate = false) }
            content {
                MaterialTheme {
                    Column {
                        TileMenuItems(
                            "a",
                            "Editor — Host",
                            emptyList(),
                            null,
                            "host",
                            false,
                            { calls += "done" },
                            {},
                            {},
                            {},
                            {},
                            {},
                            {},
                            {},
                            false,
                            onColor = { coloring.value = "a" },
                        )
                        coloring.value?.let { id ->
                            BarColorDialog(
                                f.owner,
                                f.owner.state.collectAsState().value.saved!!,
                                id,
                            ) {
                                coloring.value = null
                            }
                        }
                    }
                }
            }
            // It acts while the tile can't switch, as Label tile… does.
            compose.onNodeWithTag("Title bar color a").assertIsEnabled().performClick()
            compose.runOnIdle {
                assertEquals(listOf("done"), calls)
                assertEquals("a", coloring.value)
            }
            // A row for each level, none set: this tile's chosen.
            row("This tile").assertIsSelected().assert(hasText("None"))
            row("Session “dev”").assertIsNotSelected().assert(hasText("None"))
            row("Connection “Host”").assert(hasText("None"))
            // Its session teal: shown, its row says so.
            row("Session “dev”").performClick().assertIsSelected()
            compose
                .onNodeWithContentDescription("Title bar color Teal")
                .performScrollTo()
                .performClick()
                .assertIsSelected()
            row("Session “dev”").assert(hasText("Teal, shown"))
            // The tile's own, custom, wins; a color that isn't one says so and can't be saved.
            row("This tile").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Title bar color None").assertIsSelected()
            compose
                .onNodeWithContentDescription("Title bar color Custom")
                .performScrollTo()
                .performClick()
            compose
                .onNodeWithText("Color, as #RRGGBB")
                .performScrollTo()
                .performTextReplacement("12345")
            compose.onNodeWithText("Use a color like #5D86CF").assertExists()
            row("This tile").assert(hasText("Not a color"))
            compose.onNodeWithText("Save").assertIsNotEnabled()
            compose.onNodeWithText("Color, as #RRGGBB").performTextReplacement("#123456")
            row("This tile").assert(hasText("#123456, shown"))
            row("Session “dev”").assert(hasText("Teal"))
            // Its connection coral.
            row("Connection “Host”").performScrollTo().performClick()
            compose
                .onNodeWithContentDescription("Title bar color Coral")
                .performScrollTo()
                .performClick()
            // Each level changed is saved; one that fails keeps the dialog and says so, and a retry
            // saves what's left.
            compose.runOnIdle { f.repo.writeFailure = java.io.IOException("Color disk full") }
            compose.onNodeWithText("Save").performClick()
            compose.onNodeWithText("The color could not be saved. Retry.").assertIsDisplayed()
            compose.runOnIdle {
                f.repo.writeFailure = null
                assertNull(f.repo.saved.tiles.first { it.id == "a" }.barColor)
                assertEquals("#EF5A3A", f.catalog.value.hosts.first { it.id == "host-id" }.barColor)
                assertEquals(
                    "its other hosts stay",
                    listOf("host-id", "beta-id"),
                    f.catalog.value.hosts.map { it.id },
                )
            }
            // One save at a time.
            compose.runOnIdle {
                f.repo.gateOnWrite = f.repo.writes + 1
                f.repo.writeGate = CompletableDeferred()
            }
            compose.onNodeWithText("Save").performClick()
            compose.onNodeWithText("Save").assertIsNotEnabled()
            compose.onNodeWithText("Cancel").assertIsNotEnabled()
            compose.runOnIdle { f.repo.writeGate!!.complete(Unit) }
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                coloring.value == null
            }
            compose.runOnIdle {
                assertEquals("#123456", f.repo.saved.tiles.first { it.id == "a" }.barColor)
                assertEquals(
                    listOf(SessionBarColor("host-id", "dev", "#1E9E8A")),
                    f.repo.saved.sessionColors,
                )
            }
            // Reopened, each level shows what is set; None on the tile goes back to its session's.
            compose.runOnIdle { coloring.value = "a" }
            row("This tile").assertIsSelected().assert(hasText("#123456, shown"))
            compose.onNodeWithText("Color, as #RRGGBB").assertTextContains("#123456")
            row("Connection “Host”").assert(hasText("Coral"))
            compose
                .onNodeWithContentDescription("Title bar color None")
                .performScrollTo()
                .performClick()
            row("Session “dev”").assert(hasText("Teal, shown"))
            compose.onNodeWithText("Save").performClick()
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                coloring.value == null
            }
            compose.runOnIdle { assertNull(f.repo.saved.tiles.first { it.id == "a" }.barColor) }
            // Cancel saves nothing.
            compose.runOnIdle { coloring.value = "a" }
            row("Session “dev”").assertIsSelected()
            compose
                .onNodeWithContentDescription("Title bar color Pink")
                .performScrollTo()
                .performClick()
            compose.onNodeWithText("Cancel").performClick()
            compose.runOnIdle {
                assertNull(coloring.value)
                assertEquals(
                    listOf(SessionBarColor("host-id", "dev", "#1E9E8A")),
                    f.repo.saved.sessionColors,
                )
            }
            // A tile that has gone shows nothing.
            compose.runOnIdle { coloring.value = "gone" }
            compose.onNodeWithText("Save").assertDoesNotExist()
        } finally {
            compose.runOnIdle {
                f.repo.writeGate?.complete(Unit)
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun dividerControlsHaveAccessibleExactActionsAndWaitWhilePending() {
        // The row of buttons above a divider edit (DesktopPopups' pane-edit bar): dividers by name
        // and one-cell steps,
        // only where a divider can move, and nothing while an edit is pending.
        val selected = mutableStateOf<UInt?>(null)
        val pending = mutableStateOf(false)
        val frame =
            TerminalWindowFrame(
                2u,
                TerminalGrid(80, 24),
                emptyList(),
                "layout",
                listOf(
                    com.tntmux.ffi.PaneDivider(0u, false, 0u, 10u, 80u, true),
                    com.tntmux.ffi.PaneDivider(1u, true, 20u, 0u, 24u, false),
                    com.tntmux.ffi.PaneDivider(2u, true, 40u, 0u, 24u, true),
                ),
            )
        val edits = mutableListOf<Pair<UInt, Int>>()
        content {
            MaterialTheme {
                DividerControls(
                    frame,
                    selected.value,
                    pending.value,
                    { selected.value = it },
                    { id, n -> edits += id to n },
                )
            }
        }
        compose.onNodeWithContentDescription("Select divider 2").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Select divider 1").performClick()
        compose.onNodeWithContentDescription("Up one cell").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Down one cell").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Select divider 3").performClick()
        compose.onNodeWithContentDescription("Left one cell").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Right one cell").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(0u to -1, 0u to 1, 2u to -1, 2u to 1), edits)
            pending.value = true
        }
        compose.onNodeWithContentDescription("Left one cell").assertIsNotEnabled()
        compose.runOnIdle { selected.value = 1u }
        compose.onNodeWithContentDescription("Up one cell").assertDoesNotExist()
        compose.onNodeWithContentDescription("Right one cell").assertDoesNotExist()
    }

    @Test
    fun theExtraKeysRowViewPressesNothingWhileDisabled() {
        // The desktop's controller also drops keys while its pane can't take them; the row itself
        // presses nothing while it isn't enabled either, TalkBack's click and long click included.
        val pressed = mutableListOf<Any>()
        compose.runOnUiThread {
            val row = ExtraKeysRowView(activity.get())
            activity.get().setContentView(row)
            fun find(v: View, description: String): View? =
                if (v.contentDescription == description) v
                else
                    (v as? ViewGroup)?.let { g ->
                        (0 until g.childCount).firstNotNullOfOrNull {
                            find(g.getChildAt(it), description)
                        }
                    }
            val gs = SavedMacro("macro_1", "gs", "git status\n")
            fun show(enabled: Boolean) =
                row.show(
                    ExtraKeyCatalog.resolve(null, emptyList()) + MacroKey(gs),
                    2,
                    ModifierLatch(),
                    enabled,
                    { pressed += it },
                    { modifier, lock -> pressed += modifier to lock },
                    { pressed += it },
                    { pressed += it },
                    { pressed += "edit" },
                    keyboardKey = true,
                ) {
                    pressed += "keyboard"
                }
            fun pressAll() {
                find(row, "Terminal key Esc")!!.performClick()
                find(row, "Macro gs")!!.performClick()
                find(row, "Control modifier")!!.performClick()
                find(row, "Control modifier")!!.performAccessibilityAction(
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK,
                    null,
                )
                // The editor's key opens it on a click or a long click.
                find(row, "Edit extra keys")!!.performClick()
                find(row, "Edit extra keys")!!.performLongClick()
                // So does the keyboard's, shown while the keyboard is hidden.
                find(row, "Show keyboard")!!.performClick()
            }
            // Before it's first shown, "…" and "⌨" press nothing.
            find(row, "Edit extra keys")!!.performClick()
            find(row, "Show keyboard")!!.performClick()
            assertEquals(emptyList<Any>(), pressed)
            show(false)
            pressAll()
            assertEquals(emptyList<Any>(), pressed)
            show(true)
            pressAll()
            assertEquals(
                listOf(
                    ExtraKey.ESCAPE,
                    gs,
                    TerminalModifier.CTRL to false,
                    TerminalModifier.CTRL to true,
                    "edit",
                    "edit",
                    "keyboard",
                ),
                pressed,
            )
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun openingTileMenuOnUnfocusedTopTileDoesNotShowImeOrResizePopupsWhileOpen() {
        val f =
            SavedWorkspaceFixture(
                desktopCollection(),
                preferences = SavedPreferences(extraKeys = emptyList(), keysWithoutKeyboard = true),
                native = true,
            )
        var view: DesktopView? = null
        fun frame(ms: Long = 40) = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        }
        fun ime(bottom: Int) = compose.runOnUiThread {
            val ime = WindowInsets.Type.ime()
            activity
                .get()
                .window
                .decorView
                .dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setInsets(ime, Insets.of(0, 0, 0, bottom))
                        .setVisible(ime, bottom > 0)
                        .build(),
                )
        }
        try {
            compose.runOnUiThread {
                val desktop = testDesktopView(activity.get(), f.owner)
                view = desktop
                activity
                    .get()
                    .setContentView(
                        FrameLayout(activity.get()).apply {
                            addView(desktop, FrameLayout.LayoutParams(400, 320))
                        },
                    )
                desktop.shown = true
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
            val desktop = view!!
            val popupsView = desktop.findViewById<View>(R.id.desktop_popups)!!
            // Open keyboard on focused tile a so keyboardRequested is true and popupsView has a
            // non-zero bottom margin.
            compose.runOnUiThread { desktop.softKeyboardRequested = true }
            ime(120)
            frame()
            assertEquals(
                120,
                (popupsView.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin,
            )
            val showsBefore = compose.runOnUiThread {
                desktop.glView.softKeyboardShowsForTesting()
            }

            // Tap unfocused tile b's title chip at the top of the screen: focus moves to b and its
            // tile menu opens, without issuing a competing showIme() or resizing popupsView while
            // the menu is visible.
            val chipB = compose.runOnUiThread {
                desktop.scene.value.layout!!
                    .tiles
                    .first { it.tile.id == "b" }
                    .rect
                    .let {
                        (it.left + 20f) to (it.top + 12f)
                    }
            }
            touchView(desktop, MotionEvent.ACTION_DOWN, Triple(0, chipB.first, chipB.second))
            touchView(desktop, MotionEvent.ACTION_UP, Triple(0, chipB.first, chipB.second))
            compose.waitUntil(2_000) {
                frame()
                f.owner.state.value.saved?.focusedTileId == "b" &&
                    compose.runOnUiThread { desktop.popups.menu?.tileId == "b" }
            }
            frame()
            assertEquals(
                "opening TileMenu on an unfocused tile must not call showIme() while menu is open",
                showsBefore,
                compose.runOnUiThread { desktop.glView.softKeyboardShowsForTesting() },
            )
            fun windowFocus(focused: Boolean) = compose.runOnUiThread {
                activity.get().window.decorView.dispatchWindowFocusChanged(focused)
                android.view.ViewTreeObserver::class
                    .java
                    .getDeclaredMethod(
                        "dispatchOnWindowFocusChange",
                        Boolean::class.javaPrimitiveType,
                    )
                    .apply { isAccessible = true }
                    .invoke(desktop.viewTreeObserver, focused)
            }
            // IME hiding underneath the focusable PopupWindow (after window focus leaves for the
            // popup) must not resize popupsView while TileMenu stays open.
            windowFocus(false)
            ime(0)
            frame()
            assertEquals(
                "popupsView bottomMargin must stay frozen while TileMenu is open",
                120,
                (popupsView.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin,
            )
            // Dismissing the menu returns window focus, syncs popupsView bottomMargin, and
            // restores keyboard once for b.
            compose.runOnUiThread { desktop.popups.menu = null }
            windowFocus(true)
            frame()
            assertEquals(0, (popupsView.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin)
            assertTrue(compose.runOnUiThread { desktop.softKeyboardRequested })
            assertEquals(
                showsBefore + 1,
                compose.runOnUiThread { desktop.glView.softKeyboardShowsForTesting() },
            )
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun tileMenuAnchorClampsToViewportAndBoundedMenuDoesNotScrollOnSelection() {
        assertEquals(
            PixelRect(0, 0, 108, 26),
            clampTileMenuAnchor(PixelRect(-12, -10, 120, 36), 400, 320),
        )
        assertEquals(
            PixelRect(0, 0, 0, 0),
            clampTileMenuAnchor(PixelRect(-50, -40, 30, 20), 400, 320),
        )
        assertEquals(
            PixelRect(350, 300, 50, 20),
            clampTileMenuAnchor(PixelRect(350, 300, 120, 36), 400, 320),
        )
        assertEquals(
            PixelRect(20, 16, 100, 32),
            clampTileMenuAnchor(PixelRect(20, 16, 100, 32), 400, 320),
        )
        assertEquals(
            PixelRect(0, 0, 0, 0),
            clampTileMenuAnchor(PixelRect(10, 10, 40, 20), -10, -20),
        )
        assertEquals(100.dp, maxTileMenuHeight(100.dp))
        assertEquals(160.dp, maxTileMenuHeight(200.dp))
        assertEquals(795.dp, maxTileMenuHeight(891.dp))
        assertEquals(224.dp, maxTileMenuHeight(0.dp, 320.dp))
        assertEquals(0f, NoAutoScrollBringIntoViewSpec.calculateScrollDistance(40f, 48f, 300f))

        val manyWindows = (2..21).map { i -> TerminalWindow(i.toULong(), "win-$i") }
        val f =
            SavedWorkspaceFixture(
                desktopCollection(),
                transformSnapshot = { screen ->
                    if (screen.sessionId != 42uL) screen
                    else {
                        val template = screen.windows.single()
                        screen.copy(
                            windows =
                                manyWindows.mapIndexed { index, w ->
                                    template.copy(
                                        id = w.id,
                                        name = w.name,
                                        active = index == 0,
                                        panes =
                                            template.panes.map {
                                                it.copy(id = (100 + index).toULong())
                                            },
                                    )
                                },
                        )
                    }
                },
            )
        val scrollState = ScrollState(0)
        val mode = mutableStateOf(InputMode.Touch)
        val fakeInputMode =
            object : InputModeManager {
                override val inputMode: InputMode
                    get() = mode.value

                override fun requestInputMode(inputMode: InputMode): Boolean {
                    mode.value = inputMode
                    return true
                }
            }
        val popups =
            DesktopPopups(
                newWindow = {},
                commands = {},
                chooseTarget = {},
                openLink = {},
                copyLink = {},
                runAction = {},
            )
        try {
            compose.runOnUiThread {
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idle() }
                f.owner.controller("a") != null
            }
            compose.runOnUiThread { f.owner.controller("a")!!.showPresentation(popups) }
            compose.waitUntil(3_000) {
                compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idle() }
                f.owner.controller("a")?.state?.value is TerminalUiState.Live
            }
            val menu = TileMenuAt("a", "Editor", PixelRect(-12, -10, 120, 36), "host")
            popups.menu = menu
            content {
                MaterialTheme {
                    CompositionLocalProvider(LocalInputModeManager provides fakeInputMode) {
                        Box(Modifier.size(360.dp, 320.dp)) {
                            popups.menu?.let { current ->
                                TileMenuPopup(f.owner, popups, current, scrollState)
                            }
                        }
                    }
                }
            }
            compose.waitUntil(2_000) { scrollState.maxValue > 0 }
            assertEquals(0, scrollState.value)
            // Keyboard mode falls back to the platform BringIntoViewSpec cleanly, then Touch mode
            // suppresses focus/click scroll jumps.
            compose.runOnIdle { mode.value = InputMode.Keyboard }
            compose.waitForIdle()
            compose.runOnIdle { mode.value = InputMode.Touch }
            compose.waitForIdle()
            // Selecting an item near the top of a bounded, scrollable tile menu must not jump the
            // scroll position before or after acting. (Window 3 belongs to tile b in the fixture.)
            compose.onNodeWithTag("Choose tmux window 4").performClick()
            compose.waitUntil(2_000) {
                compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idle() }
                popups.menu == null && f.owner.controller("a")?.binding?.value?.windowId == 4uL
            }
            assertEquals(0, scrollState.value)
        } finally {
            compose.runOnIdle {
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun viewportAreaFractionAndTileMenuWindowSizingToggleWork() {
        assertEquals(0f, viewportAreaFraction(PixelRect(0, 0, 100, 100), 0, 100), 0.001f)
        assertEquals(0f, viewportAreaFraction(PixelRect(0, 0, 100, 100), 100, 0), 0.001f)
        assertEquals(1f, viewportAreaFraction(PixelRect(0, 0, 400, 800), 400, 800), 0.001f)
        assertEquals(0.25f, viewportAreaFraction(PixelRect(0, 0, 200, 400), 400, 800), 0.001f)
        assertEquals(0.125f, viewportAreaFraction(PixelRect(-100, 0, 200, 400), 400, 800), 0.001f)
        assertEquals(0f, viewportAreaFraction(PixelRect(500, 0, 200, 400), 400, 800), 0.001f)
        val savedForSizing = desktopCollection().copy(fullscreenTileId = "a")
        val tileA = savedForSizing.tiles.first { it.id == "a" }
        val presentation = DesktopPresentation(1f, { 8f to 16f }, { it })
        fun makeLayout(rect: PixelRect, bar: Int = 0) =
            DesktopLayout(
                viewportSaved = true,
                camera =
                    savedForSizing.viewport ?: com.tntmux.core.model.DesktopViewport(0f, 0f, 1f),
                fullscreen = "a",
                tiles =
                    listOf(
                        DesktopTileLayout(
                            tile = tileA,
                            index = 0,
                            rect = rect,
                            bar = bar,
                            chromeScale = 1f,
                            focused = true,
                            exposed = true,
                            partial = false,
                        ),
                    ),
                width = rect.width,
                height = rect.height,
                area = rect,
            )
        // Zero-width, zero-height, and missing-controller fullscreen layouts are safe no-ops.
        presentation.prepareSizing(
            savedForSizing,
            makeLayout(PixelRect(0, 0, 0, 400)),
            emptyMap(),
            emptyMap(),
            wholePixelRows = false,
            freezeFit = false,
            windowSizing = com.tntmux.core.model.SavedWindowSizing(),
        )
        presentation.prepareSizing(
            savedForSizing,
            makeLayout(PixelRect(0, 0, 400, 40), bar = 40),
            emptyMap(),
            emptyMap(),
            wholePixelRows = false,
            freezeFit = false,
            windowSizing = com.tntmux.core.model.SavedWindowSizing(),
        )
        presentation.prepareSizing(
            savedForSizing,
            makeLayout(PixelRect(0, 0, 400, 600), bar = 40),
            emptyMap(),
            emptyMap(),
            wholePixelRows = false,
            freezeFit = false,
            windowSizing = com.tntmux.core.model.SavedWindowSizing(),
        )

        val f = SavedWorkspaceFixture(desktopCollection())
        val popups =
            DesktopPopups(
                newWindow = {},
                commands = {},
                chooseTarget = {},
                openLink = {},
                copyLink = {},
                runAction = {},
            )
        try {
            compose.runOnUiThread {
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idle() }
                f.owner.controller("a") != null
            }
            compose.runOnUiThread { f.owner.controller("a")!!.showPresentation(popups) }
            compose.waitUntil(3_000) {
                compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idle() }
                f.owner.controller("a")?.windowPinned?.value == true
            }
            popups.menu = TileMenuAt("a", "Editor", PixelRect(0, 0, 120, 36), "host")
            content {
                MaterialTheme {
                    Box(Modifier.size(360.dp, 640.dp)) {
                        popups.menu?.let { current ->
                            TileMenuPopup(f.owner, popups, current, ScrollState(0))
                        }
                    }
                }
            }
            compose.onNodeWithText("Follow window size").assertExists().performClick()
            compose.waitUntil(2_000) {
                compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idle() }
                popups.menu == null && f.owner.controller("a")?.windowPinned?.value == false
            }
            compose.runOnIdle {
                popups.menu = TileMenuAt("a", "Editor", PixelRect(0, 0, 120, 36), "host")
            }
            compose.onNodeWithText("Fit to tile").assertExists().performClick()
            compose.waitUntil(2_000) {
                compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idle() }
                popups.menu == null && f.owner.controller("a")?.windowPinned?.value == true
            }
            // In fullscreen, the window sizing toggle is hidden.
            kotlinx.coroutines.runBlocking { assertTrue(f.owner.fullscreen("a").await()) }
            compose.runOnIdle {
                popups.menu = TileMenuAt("a", "Editor", PixelRect(0, 0, 120, 36), "host")
            }
            compose.onNodeWithText("Follow window size").assertDoesNotExist()
            compose.onNodeWithText("Fit to tile").assertDoesNotExist()
            // Non-live tile (b is not presented yet) and missing tile (controller == null) hide it.
            compose.runOnIdle {
                popups.menu = TileMenuAt("b", "Build", PixelRect(0, 0, 120, 36), "host")
            }
            compose.onNodeWithText("Follow window size").assertDoesNotExist()
            compose.onNodeWithText("Fit to tile").assertDoesNotExist()
            compose.runOnIdle {
                popups.menu = TileMenuAt("missing", "Offline", PixelRect(0, 0, 120, 36), "host")
            }
            compose.onNodeWithText("Follow window size").assertDoesNotExist()
            compose.onNodeWithText("Fit to tile").assertDoesNotExist()
        } finally {
            compose.runOnIdle {
                activity.get().setContent {}
                f.close()
            }
        }
    }
}
