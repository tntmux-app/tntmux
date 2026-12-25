package com.tntmux.core.workspace

import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionBarColor
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.CollectionFixture
import com.tntmux.core.testing.TerminalFixture
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.ffi.BusyReason
import com.tntmux.ffi.InvalidArgumentReason
import com.tntmux.ffi.RejectionReason
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.TimeoutOperation
import com.tntmux.ffi.TntmuxException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * tmux renames and kills (`docs/behavior/storage-and-hosts.md#renames-and-kills`): what a rename
 * takes, what killing a pane, window, or session closes, and how each reaches tmux.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TmuxManagementTest {
    @Test
    fun namesAreCheckedAsTheCoreChecksThem() {
        assertNull(tmuxNameProblem("it's #1 \$HOME ~", false))
        assertNull(tmuxNameProblem("build box", true))
        assertNull("a window's may be empty", tmuxNameProblem("", false))
        assertEquals("Enter a name.", tmuxNameProblem("", true))
        assertEquals("No spaces at the start or end.", tmuxNameProblem(" lead", false))
        assertEquals("No spaces at the start or end.", tmuxNameProblem("trail ", true))
        assertEquals("At most 160 characters.", tmuxNameProblem("x".repeat(161), false))
        assertNull(
            "160 characters, each two UTF-16 units",
            tmuxNameProblem("😀".repeat(160), false),
        )
        assertEquals("No control characters.", tmuxNameProblem("a\u0007b", false))
        assertEquals("It can't end with ;", tmuxNameProblem("a;", false))
        assertEquals("A session name can't hold : or .", tmuxNameProblem("a:b", true))
        assertEquals("A session name can't hold : or .", tmuxNameProblem("a.b", true))
        assertNull("a window's may", tmuxNameProblem("a:b.c", false))
    }

    @Test
    fun aKilledSessionClosesTheTilesShowingIt() {
        val identity = SessionTargetIdentity(1u, 2u, 3u)
        val a =
            SavedTile(
                "a",
                host().id,
                host().connectionFingerprint(),
                42u,
                identity,
                2u,
                7u,
                TerminalGrid(80, 24),
                sessionName = "main",
            )
        val saved =
            SavedCollection(
                tiles =
                    listOf(
                        a,
                        a.copy(id = "c", windowId = 92u),
                        a.copy(
                            id = "other session",
                            sessionId = 43u,
                            windowId = 3u,
                        ),
                        a.copy(
                            id = "other server",
                            identity = SessionTargetIdentity(9u, 2u, 3u),
                            windowId = 4u,
                        ),
                        a.copy(
                            id = "other host",
                            hostFingerprint = host().copy(port = 2200).connectionFingerprint(),
                            windowId = 5u,
                        ),
                    ),
            )
        assertEquals(setOf("a", "c"), saved.sessionTileIds("a"))
        assertEquals(emptySet<String>(), saved.sessionTileIds("gone"))
    }

    @Test
    fun aRefusalUsesTypedWording() {
        assertEquals(
            "tmux didn't take the change.",
            tmuxEditFailure(
                TntmuxException.Rejected(RejectionReason.COMMAND_REJECTED, RetryClass.FATAL, null),
            ),
        )
        for ((detail, message) in
            listOf(
                "no space for new pane" to "no space for new pane",
                "no space\n  for new pane" to "no space for new pane",
                "bad\u202e name" to "tmux didn't take the change.",
                "" to "tmux didn't take the change.",
            )) {
            assertEquals(
                message,
                tmuxEditFailure(
                    TntmuxException.Rejected(
                        RejectionReason.COMMAND_REJECTED,
                        RetryClass.FATAL,
                        detail,
                    ),
                ),
            )
        }
        assertEquals("tmux didn't take it.", tmuxEditFailure(IllegalStateException("")))
        assertEquals(
            "That window or pane is gone.",
            tmuxEditFailure(TntmuxException.PaneGone(RetryClass.NEEDS_USER)),
        )
        assertEquals(
            "tmux did not confirm the change. Refresh and check before trying again.",
            tmuxEditFailure(TntmuxException.Closed(RetryClass.FATAL)),
        )
        assertEquals(
            "tmux did not confirm the change. Refresh and check before trying again.",
            tmuxEditFailure(TntmuxException.RetryableTransport(RetryClass.TRANSIENT)),
        )
        for ((reason, message) in
            mapOf(
                RejectionReason.LAYOUT_CHANGED to "The pane layout changed. Refresh and try again.",
                RejectionReason.LAYOUT_UNAVAILABLE to "The window has no layout yet.",
                RejectionReason.UNZOOM_REQUIRED to
                    "Unzoom the tmux window before rearranging panes.",
                RejectionReason.DIVIDER_GONE to "This divider no longer exists.",
                RejectionReason.DIVIDER_NOT_RESIZABLE to "This divider cannot be resized.",
                RejectionReason.DIVIDER_AT_LIMIT to "This divider is at its minimum-size limit.",
                RejectionReason.SCROLLBARS_ENABLED to
                    "Pane resizing requires tmux pane-scrollbars off.",
                RejectionReason.NOT_WINDOW_OWNER to "Show this tile first.",
                RejectionReason.GRID_NOT_APPLIED to "tmux did not apply the requested window size.",
                RejectionReason.OUTPUT_SELECTION_CHANGED to
                    "The selected window changed. Try again.",
                RejectionReason.REPLACEMENT_WINDOW_NOT_REMOVED to
                    "The tmux target changed, and the window created in its replacement could not be removed.",
            )) assertEquals(
            message,
            tmuxEditFailure(TntmuxException.Rejected(reason, RetryClass.FATAL, null)),
        )
        for ((reason, message) in
            mapOf(
                InvalidArgumentReason.INVALID_NAME to "Choose a valid tmux name.",
                InvalidArgumentReason.INVALID_GRID to
                    "The window size must be at least two cells in each direction.",
                InvalidArgumentReason.INVALID_PANE_SELECTION to
                    "Choose a valid pane in this window.",
                InvalidArgumentReason.INVALID_DISPLACEMENT to
                    "Choose a valid divider displacement.",
            )) assertEquals(
            message,
            tmuxEditFailure(TntmuxException.InvalidArgument(reason, RetryClass.FATAL)),
        )
        assertEquals(
            "Check the requested tmux change.",
            tmuxEditFailure(
                TntmuxException.InvalidArgument(
                    InvalidArgumentReason.INPUT_TOO_LARGE,
                    RetryClass.FATAL,
                ),
            ),
        )
        assertEquals(
            "tmux did not confirm the change. Refresh and check before trying again.",
            tmuxEditFailure(
                TntmuxException.Timeout(TimeoutOperation.REQUEST_DEADLINE, RetryClass.TRANSIENT),
            ),
        )
        assertEquals(
            "A tmux operation is already pending.",
            tmuxEditFailure(TntmuxException.Busy(BusyReason.GEOMETRY_PENDING, RetryClass.FATAL)),
        )
        assertEquals(
            "The tmux target changed. Choose a session again.",
            tmuxEditFailure(TntmuxException.TargetChanged(RetryClass.NEEDS_USER)),
        )
        assertEquals(
            "tmux didn't take the change.",
            tmuxEditFailure(TntmuxException.Internal(RetryClass.TRANSIENT)),
        )
        assertEquals("other", tmuxEditFailure(IllegalStateException("other")))
        assertEquals("tmux didn't take it.", tmuxEditFailure(IllegalStateException()))
    }

    @Test
    fun anEditGoesToTheWindowAndPaneItsTileShowedWhenAsked() = runBlocking {
        val f = TerminalFixture()
        val controller = f.create()
        // Not live yet: nothing to name or edit.
        val early = tmuxManage("t", TmuxManageKind.KILL_WINDOW, controller)
        assertEquals(
            listOf(null, null, "") as List<Any?>,
            listOf(early.windowId, early.paneId, early.target),
        )
        assertEquals("Connect this tile first.", controller.manage(early, ""))
        assertEquals(
            "Connect this tile first.",
            controller.manage(TmuxManage("t", TmuxManageKind.KILL_PANE, "", 2u, 7u), ""),
        )
        assertTrue(f.connection.swaps.tmuxEdits.isEmpty())
        f.runCurrent()
        val window = controller.frame.value!!.id
        val asked = tmuxManage("t", TmuxManageKind.KILL_PANE, controller)
        assertEquals(listOf(window, 7uL) as List<Any?>, listOf(asked.windowId, asked.paneId))
        assertEquals(
            (controller.state.value as TerminalUiState.Live).sessionName,
            tmuxManage("t", TmuxManageKind.RENAME_SESSION, controller).target,
        )
        for (kind in TmuxManageKind.entries) assertNull(
            controller.manage(tmuxManage("t", kind, controller), "it's #1"),
        )
        assertEquals(
            listOf(
                "rename-window $window it's #1",
                "rename-session it's #1",
                "kill-pane 7",
                "kill-window $window",
                "kill-session",
            ),
            f.connection.swaps.tmuxEdits,
        )
        // The pane asked about, not one focused since.
        assertNull(controller.manage(TmuxManage("t", TmuxManageKind.KILL_PANE, "", window, 8u), ""))
        assertEquals("kill-pane 8", f.connection.swaps.tmuxEdits.last())
        f.connection.swaps.failure =
            TntmuxException.Rejected(RejectionReason.COMMAND_REJECTED, RetryClass.FATAL, null)
        assertEquals("tmux didn't take the change.", controller.manage(asked, ""))
        f.connection.swaps.failure = null
        // Hidden (here, in the background), its window is tmux's other clients' to size and edit
        // until it shows: its
        // window and pane edits wait, saying so, and a bound split sends nothing; its session's
        // edits still go.
        // (A split asked just before it hid finds it hidden once its turn comes, and is dropped
        // too.)
        controller.splitPane(beside = true)
        controller.setPresentationForeground(false)
        f.runCurrent()
        assertTrue(controller.outputSuspended.value)
        assertTrue(f.connection.swaps.edits.isEmpty())
        assertEquals("Show this tile first.", controller.manage(asked, ""))
        assertEquals(
            "Show this tile first.",
            controller.manage(TmuxManage("t", TmuxManageKind.RENAME_WINDOW, "", window, 7u), "w"),
        )
        assertNull(
            controller.manage(TmuxManage("t", TmuxManageKind.RENAME_SESSION, "", window, 7u), "s"),
        )
        assertEquals("rename-session s", f.connection.swaps.tmuxEdits.last())
        controller.splitPane(beside = true)
        f.runCurrent()
        assertTrue(f.connection.swaps.edits.isEmpty())
        f.close(controller)
        // Nor does a closed one, though its last frame stays.
        controller.splitPane(beside = true)
        assertTrue(f.connection.swaps.edits.isEmpty())
    }

    @Test
    fun aTileWithNoControllerOrPaneHasNothingToEdit() = runBlocking {
        for (kind in TmuxManageKind.entries) {
            val manage = tmuxManage("t", kind, null)
            assertEquals(
                listOf("t", kind, "", null, null) as List<Any?>,
                listOf(manage.tileId, manage.kind, manage.target, manage.windowId, manage.paneId),
            )
        }
        val f = TerminalFixture()
        val controller = f.create()
        f.runCurrent()
        val window = controller.frame.value!!.id
        assertEquals(
            "Connect this tile first.",
            controller.manage(TmuxManage("t", TmuxManageKind.KILL_PANE, "", window, null), ""),
        )
        assertTrue(f.connection.swaps.tmuxEdits.isEmpty())
        // Cancelling the edit cancels its caller; it is never a refusal to show.
        f.connection.swaps.failure = kotlinx.coroutines.CancellationException("left")
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            runBlocking {
                controller.manage(TmuxManage("t", TmuxManageKind.KILL_WINDOW, "", window, 7u), "")
            }
        }
        f.close(controller)
    }

    @Test
    fun aKillTmuxTookClosesTheTilesShowingWhatItEnded() = runTest {
        // a's window has two panes, b's one; c and d show two windows of a third session.
        val c =
            twoTileCollection()
                .tiles
                .first()
                .copy(id = "c", sessionId = 44u, windowId = 5u, paneId = 10u)
        val d = c.copy(id = "d", windowId = 6u, paneId = 11u)
        val f =
            CollectionFixture(this, twoTileCollection().let { it.copy(tiles = it.tiles + c + d) })
        val seed = f.seed
        f.seed = { id ->
            seed(id).let { screen ->
                when (id) {
                    42uL ->
                        screen.copy(
                            windows =
                                screen.windows.map { window ->
                                    window.copy(
                                        panes =
                                            listOf(
                                                window.panes.single(),
                                                window.panes.single().copy(id = 9u, x = 40u),
                                            ),
                                    )
                                },
                        )
                    44uL ->
                        screen.copy(
                            windows =
                                screen.windows.flatMap { window ->
                                    listOf(
                                        window.copy(
                                            id = 5u,
                                            panes = window.panes.map { it.copy(id = 10u) },
                                        ),
                                        window.copy(
                                            id = 6u,
                                            active = false,
                                            panes = window.panes.map { it.copy(id = 11u) },
                                        ),
                                    )
                                },
                        )
                    else -> screen
                }
            }
        }
        val gate = CompletableDeferred<Unit>()
        f.raw.onOpen = { _, connection ->
            connection.apply { if (snapshots.single().sessionId == 44uL) snapshotGate = gate }
        }
        f.owner.foregroundEntry()
        runCurrent()
        fun tiles() = f.repo.saved.tiles.map { it.id }
        fun edits(session: ULong) =
            f.raw.connections.first { it.snapshots.first().sessionId == session }.swaps
        fun sent(session: ULong) =
            f.raw.connections
                .filter { it.snapshots.first().sessionId == session }
                .flatMap { it.swaps.tmuxEdits }
        suspend fun run(manage: TmuxManage, name: String = ""): String? =
            f.owner.runTmux(manage, name).also { runCurrent() }.await().also { runCurrent() }
        // c isn't live yet: nothing is sent and nothing closes.
        assertNotNull(f.owner.controller("c"))
        assertEquals(
            "Connect this tile first.",
            run(tmuxManage("c", TmuxManageKind.KILL_SESSION, f.owner.controller("c"))),
        )
        assertEquals(emptyList<String>(), sent(44u))
        assertEquals(listOf("a", "b", "c", "d"), tiles())
        gate.complete(Unit)
        runCurrent()
        val a = f.owner.controller("a")!!
        // A rename closes nothing.
        assertNull(run(tmuxManage("a", TmuxManageKind.RENAME_WINDOW, a), "logs"))
        assertEquals(listOf("a", "b", "c", "d"), tiles())
        // A pane with a sibling leaves its tile, as does the last pane of a window the tile no
        // longer shows.
        assertNull(run(TmuxManage("a", TmuxManageKind.KILL_PANE, "", 2u, 9u)))
        assertNull(run(TmuxManage("b", TmuxManageKind.KILL_PANE, "", 99u, 8u)))
        assertEquals(listOf("rename-window 2 logs", "kill-pane 9"), edits(42u).tmuxEdits)
        assertEquals(listOf("kill-pane 8"), edits(43u).tmuxEdits)
        assertEquals(listOf("a", "b", "c", "d"), tiles())
        // A refusal says why and closes nothing.
        edits(42u).failure =
            TntmuxException.Rejected(RejectionReason.COMMAND_REJECTED, RetryClass.FATAL, null)
        assertEquals(
            "tmux didn't take the change.",
            run(tmuxManage("a", TmuxManageKind.KILL_WINDOW, a)),
        )
        assertEquals(listOf("a", "b", "c", "d"), tiles())
        edits(42u).failure = null
        // Every tile of a killed session goes, the last pane's tile with its window, and a killed
        // window's.
        assertNull(run(tmuxManage("c", TmuxManageKind.KILL_SESSION, f.owner.controller("c"))))
        assertEquals(listOf("kill-session"), sent(44u))
        assertEquals(listOf("a", "b"), tiles())
        assertNull(run(tmuxManage("b", TmuxManageKind.KILL_PANE, f.owner.controller("b"))))
        assertEquals(listOf("kill-pane 8", "kill-pane 8"), edits(43u).tmuxEdits)
        assertEquals(listOf("a"), tiles())
        assertNull(run(tmuxManage("a", TmuxManageKind.KILL_WINDOW, a)))
        assertEquals(emptyList<String>(), tiles())
        f.finish()
    }

    @Test
    fun aSessionsRenameMovesItsTitleBarColorAndItsTilesRememberedNameAndARefusalMovesNothing() =
        runTest {
            // a and c show two windows of session 42 (tmux's "remote"), b session 43, which tmux
            // also names "remote" here.
            val base = twoTileCollection()
            val c = base.tiles.first().copy(id = "c", windowId = 5u, paneId = 10u)
            val colors =
                listOf(
                    SessionBarColor("host-id", "remote", "#1E9E8A"),
                    SessionBarColor("other", "remote", "#9A6FD0"),
                    SessionBarColor("host-id", "gone", "#EF5A3A"),
                )
            val f =
                CollectionFixture(
                    this,
                    base.copy(
                        tiles = (base.tiles + c).map { it.copy(sessionName = "remote") },
                        sessionColors = colors,
                    ),
                )
            val seed = f.seed
            f.seed = { id ->
                seed(id).let { screen ->
                    if (id != 42uL) screen
                    else
                        screen.copy(
                            windows =
                                screen.windows +
                                    screen.windows
                                        .single()
                                        .copy(
                                            id = 5u,
                                            active = false,
                                            panes =
                                                screen.windows.single().panes.map {
                                                    it.copy(id = 10u)
                                                },
                                        ),
                        )
                }
            }
            f.owner.foregroundEntry()
            runCurrent()
            val a = f.owner.controller("a")!!
            fun names() = f.repo.saved.tiles.associate { it.id to it.sessionName }
            suspend fun run(tile: String, name: String): String? =
                f.owner
                    .runTmux(
                        tmuxManage(
                            tile,
                            TmuxManageKind.RENAME_SESSION,
                            f.owner.controller(tile),
                        ),
                        name,
                    )
                    .also { runCurrent() }
                    .await()
                    .also { runCurrent() }
            // A refusal moves nothing. (a and c each have a connection to session 42.)
            val edits =
                f.raw.connections.filter { it.snapshots.first().sessionId == 42uL }.map { it.swaps }
            edits.forEach {
                it.failure =
                    TntmuxException.Rejected(
                        RejectionReason.COMMAND_REJECTED,
                        RetryClass.FATAL,
                        null,
                    )
            }
            assertEquals("tmux didn't take the change.", run("a", "work"))
            assertEquals(colors, f.repo.saved.sessionColors)
            assertEquals(mapOf("a" to "remote", "b" to "remote", "c" to "remote"), names())
            edits.forEach { it.failure = null }
            // Taken: the session's tiles remember its new name, and its color moves to it; another
            // connection's stays.
            assertNull(run("a", "work"))
            assertEquals(
                listOf("rename-session work", "rename-session work"),
                edits.flatMap { it.tmuxEdits },
            )
            assertEquals(mapOf("a" to "work", "b" to "remote", "c" to "work"), names())
            assertEquals(
                listOf(
                    SessionBarColor("other", "remote", "#9A6FD0"),
                    SessionBarColor("host-id", "gone", "#EF5A3A"),
                    SessionBarColor("host-id", "work", "#1E9E8A"),
                ),
                f.repo.saved.sessionColors,
            )
            assertTrue(a.state.value is TerminalUiState.Live)
            // A session with no color keeps none: a gone session's color on the name it takes is
            // dropped.
            assertNull(run("b", "gone"))
            assertEquals(
                listOf(
                    SessionBarColor("other", "remote", "#9A6FD0"),
                    SessionBarColor("host-id", "work", "#1E9E8A"),
                ),
                f.repo.saved.sessionColors,
            )
            assertEquals(mapOf("a" to "work", "b" to "gone", "c" to "work"), names())
            // A name this app wouldn't remember (here a bidi override) takes neither, and a tile
            // gone meanwhile changes nothing.
            assertTrue(
                f.owner
                    .sessionRenamed(setOf("a", "c"), "work", "safe\u202eevil")
                    .also { runCurrent() }
                    .await(),
            )
            assertEquals(
                listOf(SessionBarColor("other", "remote", "#9A6FD0")),
                f.repo.saved.sessionColors,
            )
            assertEquals(mapOf("a" to null, "b" to "gone", "c" to null), names())
            val before = f.repo.saved
            assertTrue(
                f.owner.sessionRenamed(setOf("gone"), "gone", "x").also { runCurrent() }.await(),
            )
            assertEquals(before, f.repo.saved)
            f.finish()
        }

    @Test
    fun aKillOfATileWithNoConnectionClosesNothing() = runTest {
        // runTmux runs on the workspace's scope; a tile it has no controller for says so and keeps
        // its tiles.
        val f = CollectionFixture(this, twoTileCollection())
        f.owner.foregroundEntry()
        runCurrent()
        val result =
            f.owner.runTmux(TmuxManage("gone", TmuxManageKind.KILL_SESSION, "", 2u, 7u), "")
        runCurrent()
        assertEquals("Connect this tile first.", result.await())
        assertEquals(2, f.owner.state.value.saved!!.tiles.size)
        f.finish()
    }
}
