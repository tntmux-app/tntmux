package com.tntmux.feature.desktop

import com.tntmux.core.connections.CreatedWindow
import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.TmuxTargetService
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.connections.toCore
import com.tntmux.core.model.SavedHost
import com.tntmux.core.testing.CollectionFixture
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.session
import com.tntmux.core.testing.snapshot
import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.toCore
import com.tntmux.ffi.StructureEvent
import com.tntmux.ffi.StructureKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class TilePickerTest {
    private class Targets : TmuxTargetService {
        val calls = mutableListOf<String>()
        var gate: CompletableDeferred<Unit>? = null
        var failure: Exception? = null
        var created: (SessionSummary?) -> CreatedWindow = { error("unexpected") }

        override suspend fun newSession(host: SavedHost, name: String): CreatedWindow {
            calls += "session:$name"
            gate?.await()
            failure?.let { throw it }
            return created(null)
        }

        override suspend fun newWindow(
            host: SavedHost,
            session: SessionSummary,
            name: String,
        ): CreatedWindow {
            calls += "window:${session.id}:$name"
            gate?.await()
            failure?.let { throw it }
            return created(session)
        }
    }

    @Test
    fun listedWindowsOpenByNameAndTiledWindowsAreRevealedWithoutAnotherAttachment() = runTest {
        val f = CollectionFixture(this)
        val window = snapshot().windows.single()
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = identity.toCore(),
                    windows = listOf(window, window.copy(id = 3u, name = "logs", active = false)),
                )
        }
        f.owner.foregroundEntry()
        runCurrent()
        val picker =
            TilePicker(
                RuntimeEnvironment.getApplication().resources,
                f.owner,
                Targets(),
                backgroundScope,
            )
        val opened = mutableListOf<OpenedTile>()
        picker.pick(host(), session(43u), WindowSummary(2u, 0u, "shell", true, "shell"))
        runCurrent()
        // Acknowledging another tile never drops this completion.
        picker.openedHandled(OpenedTile("other", reveal = true))
        assertNotNull(picker.opened.value)
        picker.drain(opened)
        val first = f.repo.saved.tiles.single()
        assertEquals(listOf(OpenedTile(first.id, reveal = true)), opened)
        assertEquals(2uL to "shell", first.windowId to first.windowName)
        assertEquals(1, f.raw.openCalls)
        // The listed window is already a tile: reveal it, attach nothing, save nothing.
        val writes = f.repo.writes
        picker.pick(host(), session(43u), WindowSummary(2u, 0u, "shell", true))
        runCurrent()
        picker.drain(opened)
        assertEquals(
            listOf(OpenedTile(first.id, reveal = true), OpenedTile(first.id, reveal = true)),
            opened,
        )
        assertEquals(writes to 1, f.repo.writes to f.raw.openCalls)
        // A sibling window of the attached session goes through the live checked catalog.
        picker.pick(host(), session(43u), WindowSummary(3u, 1u, "logs", false, "logs"))
        runCurrent()
        picker.drain(opened)
        val sibling = f.repo.saved.tiles.last()
        assertEquals(OpenedTile(sibling.id, reveal = true), opened.last())
        assertEquals(3uL to "logs", sibling.windowId to sibling.windowName)
        // A session choice focuses that session's existing tile rather than duplicating it.
        picker.pick(host(), session(43u), null)
        runCurrent()
        picker.drain(opened)
        assertEquals(OpenedTile(first.id, reveal = true), opened.last())
        assertEquals(2, f.repo.saved.tiles.size)
        assertEquals(PickerState(), picker.state.value)
        f.finish()
    }

    @Test
    fun aWindowCreatedInAnAttachedSessionIsAddedOnceItsLiveCatalogShowsIt() = runTest {
        val f = CollectionFixture(this)
        val window = snapshot().windows.single()
        f.seed = { id ->
            snapshot().copy(sessionId = id, identity = identity.toCore(), windows = listOf(window))
        }
        f.owner.foregroundEntry()
        runCurrent()
        f.owner.open(host(), session(), 2u)
        runCurrent()
        val targets = Targets()
        targets.created = { session ->
            CreatedWindow(session!!, WindowSummary(9u, 1u, "api", false, "api"))
        }
        val picker =
            TilePicker(
                RuntimeEnvironment.getApplication().resources,
                f.owner,
                targets,
                backgroundScope,
                catalogWaitMillis = 60_000,
            )
        val opened = mutableListOf<OpenedTile>()
        picker.newWindow(host(), session(), "api", {})
        runCurrent()
        picker.drain(opened)
        assertTrue("Waiting for the created window's %window-add", picker.state.value.pending)
        // The attached session reports the new window; its fresh snapshot carries it.
        val connection = f.raw.connections.single()
        val created =
            window.copy(
                id = 9u,
                name = "api",
                active = false,
                panes = window.panes.map { it.copy(id = 109u) },
            )
        connection.snapshots.clear()
        connection.snapshots.add(
            snapshot()
                .copy(
                    sessionId = 42u,
                    identity = identity.toCore(),
                    windows = listOf(window, created),
                ),
        )
        f.raw.listeners
            .single()
            .onStructure(
                connection.snapshots.single().watermark + 1u,
                StructureEvent(StructureKind.WINDOW_ADD, null, 9u, null, "api", "window @9 added"),
            )
        advanceTimeBy(1_000)
        runCurrent()
        picker.drain(opened)
        assertEquals(PickerState(), picker.state.value)
        val tile = f.repo.saved.tiles.last()
        assertEquals(
            Triple(9uL, "api", OpenedTile(tile.id, reveal = true)),
            Triple(tile.windowId, tile.windowName, opened.single()),
        )
        f.finish()
    }

    @Test
    fun aWindowCreatedFromATileShowsInThatTileOnceItsLiveCatalogShowsIt() = runTest {
        // The tile menu's New window: the window opens in the tile it was made from.
        val f = CollectionFixture(this)
        val window = snapshot().windows.single()
        f.seed = { id ->
            snapshot().copy(sessionId = id, identity = identity.toCore(), windows = listOf(window))
        }
        f.owner.foregroundEntry()
        runCurrent()
        f.owner.open(host(), session(), 2u)
        runCurrent()
        val tile = f.repo.saved.tiles.single()
        val controller = f.owner.controller(tile.id)!!
        val connection = f.raw.connections.single()
        val targets = Targets()
        val picker =
            TilePicker(
                RuntimeEnvironment.getApplication().resources,
                f.owner,
                targets,
                backgroundScope,
                catalogWaitMillis = 60_000,
            )
        val opened = mutableListOf<OpenedTile>()
        fun make(id: ULong) {
            targets.created = { session ->
                CreatedWindow(session!!, WindowSummary(id, 1u, "", false))
            }
        }
        // tmux reports a window made out of band (split in two panes); the attached session's fresh
        // snapshot carries it.
        fun list(id: ULong) {
            val now = connection.snapshots.last()
            val pane = window.panes.single()
            connection.snapshots.clear()
            connection.snapshots.add(
                now.copy(
                    watermark = now.watermark + 10u,
                    windows =
                        now.windows +
                            window.copy(
                                id = id,
                                name = "",
                                active = false,
                                layoutToken = "split",
                                width = 80u,
                                height = 24u,
                                panes =
                                    listOf(
                                        pane.copy(id = id + 100u, width = 39u),
                                        pane.copy(id = id + 101u, x = 40u, width = 40u),
                                    ),
                            ),
                ),
            )
            f.raw.listeners
                .single()
                .onStructure(
                    now.watermark + 1u,
                    StructureEvent(
                        StructureKind.WINDOW_ADD,
                        null,
                        id,
                        null,
                        "",
                        "window @$id added",
                    ),
                )
        }
        // While a text step is still being sent, a listed window waits for it to settle (the tile
        // can't switch until then).
        connection.sizeGate = CompletableDeferred()
        controller.stepText(true)
        advanceTimeBy(500)
        runCurrent()
        assertTrue(controller.gridUpdate.value.pending)
        make(9u)
        picker.newWindowIn(tile)
        runCurrent()
        assertEquals(listOf("window:42:"), targets.calls)
        list(9u)
        advanceTimeBy(1_000)
        runCurrent()
        picker.drain(opened)
        assertTrue(controller.windows.value.any { it.id == 9uL })
        assertTrue("Waiting for the text step", picker.state.value.pending)
        connection.sizeGate!!.complete(Unit)
        advanceTimeBy(1_000)
        runCurrent()
        picker.drain(opened)
        assertEquals(PickerState(), picker.state.value)
        // The same tile shows it: no tile is added, and nothing is revealed.
        assertEquals(listOf(tile.id to 9uL), f.repo.saved.tiles.map { it.id to it.windowId })
        assertEquals(emptyList<OpenedTile>(), opened)
        // A window the catalog never lists: the bounded wait ends, and the checked catalog refuses
        // it visibly.
        make(11u)
        picker.newWindowIn(f.repo.saved.tiles.single())
        runCurrent()
        advanceTimeBy(60_001)
        runCurrent()
        assertEquals(
            PickerState(error = "Refresh the window catalog first. The new window stays in tmux."),
            picker.state.value,
        )
        assertEquals(9uL, f.repo.saved.tiles.single().windowId)
        picker.dismissError()
        // On an immediate dispatcher (the app's main one), the catalog change runs the wait in
        // place before the tile has
        // installed its snapshot; that install wakes the wait, well within the bound.
        val immediate =
            TilePicker(
                RuntimeEnvironment.getApplication().resources,
                f.owner,
                targets,
                backgroundScope + UnconfinedTestDispatcher(testScheduler),
                catalogWaitMillis = 60_000,
            )
        make(12u)
        immediate.newWindowIn(f.repo.saved.tiles.single())
        runCurrent()
        list(12u)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(PickerState(), immediate.state.value)
        assertEquals(12uL, f.repo.saved.tiles.single().windowId)
        // A pane edit refuses at once, before tmux makes anything; so does a picker with no
        // creation service.
        controller.setPaneEditMode(PaneEditMode.REARRANGE)
        assertEquals(PaneEditMode.REARRANGE, controller.paneEditMode.value)
        picker.newWindowIn(f.repo.saved.tiles.single())
        runCurrent()
        assertEquals(
            PickerState(error = "Finish the current terminal edit before choosing a window."),
            picker.state.value,
        )
        controller.setPaneEditMode(PaneEditMode.NONE)
        picker.dismissError()
        assertEquals(listOf("window:42:", "window:42:", "window:42:"), targets.calls)
        // A tile closed while its window is awaited: the wait ends at once, and the failure says
        // the window stays. (This
        // record has no session name, as one saved before names were: tmux is asked by the
        // session's id, with no name.)
        targets.created = { session ->
            assertEquals("", session!!.displayName)
            CreatedWindow(session, WindowSummary(10u, 1u, "", false))
        }
        picker.newWindowIn(f.repo.saved.tiles.single().copy(sessionName = null))
        runCurrent()
        assertTrue(picker.state.value.pending)
        val closed = f.owner.closeTile(tile.id)
        runCurrent()
        assertTrue(closed.await())
        assertEquals(
            PickerState(error = "The tile closed or changed; its new window stays in tmux."),
            picker.state.value,
        )
        // And a tile with no terminal makes nothing.
        picker.dismissError()
        picker.newWindowIn(tile)
        runCurrent()
        assertEquals(
            PickerState(error = "Connect this tile before choosing a window."),
            picker.state.value,
        )
        assertEquals(listOf("window:42:", "window:42:", "window:42:", "window:42:"), targets.calls)
        // A switch that reaches a tile already closed says so.
        val switched = f.owner.switchWindow(tile.id, 9u)
        runCurrent()
        assertFalse(switched.await())
        assertEquals("That tile was closed.", f.owner.state.value.error)
        f.finish()
    }

    @Test
    fun createdTargetsWaitForTheAttachedCatalogThenOpenAndFailuresStayVisible() = runTest {
        val f = CollectionFixture(this)
        val window = snapshot().windows.single()
        f.seed = { id ->
            snapshot().copy(sessionId = id, identity = identity.toCore(), windows = listOf(window))
        }
        f.owner.foregroundEntry()
        runCurrent()
        val targets = Targets()
        val picker =
            TilePicker(
                RuntimeEnvironment.getApplication().resources,
                f.owner,
                targets,
                backgroundScope,
                catalogWaitMillis = 1_000,
            )
        val opened = mutableListOf<OpenedTile>()
        var refreshed = 0
        // New session: nothing is attached yet, so the created window binds directly.
        targets.created = { CreatedWindow(session(44u), WindowSummary(2u, 0u, "", true)) }
        picker.newSession(host(), "fresh", { refreshed++ })
        runCurrent()
        picker.drain(opened)
        assertEquals(listOf("session:fresh"), targets.calls)
        assertEquals(1, refreshed)
        assertEquals(44uL to 2uL, f.repo.saved.tiles.single().let { it.sessionId to it.windowId })
        assertEquals(OpenedTile(f.repo.saved.tiles.single().id, reveal = true), opened.single())
        // New window in that now attached session: it never reaches the live catalog here, so the
        // bounded wait ends and the checked catalog refuses it visibly instead of guessing.
        targets.created = { session ->
            CreatedWindow(session!!, WindowSummary(9u, 1u, "api", false))
        }
        picker.newWindow(host(), session(44u), "api", { refreshed++ })
        runCurrent()
        picker.drain(opened)
        assertTrue(picker.state.value.pending)
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(PickerState(error = "Refresh the window catalog first"), picker.state.value)
        assertEquals(2, refreshed)
        assertEquals(1, opened.size)
        picker.dismissError()
        assertEquals(PickerState(), picker.state.value)
        // One action at a time; a second request while pending is ignored.
        targets.gate = CompletableDeferred()
        targets.created = { CreatedWindow(session(45u), WindowSummary(2u, 0u, "", true)) }
        picker.newSession(host(), "slow", {})
        runCurrent()
        picker.drain(opened)
        picker.newSession(host(), "ignored", {})
        runCurrent()
        picker.drain(opened)
        targets.failure = SessionListFailure(SessionFailureKind.PROTOCOL)
        targets.gate!!.complete(Unit)
        runCurrent()
        assertEquals(
            PickerState(error = SessionListFailure(SessionFailureKind.PROTOCOL).message),
            picker.state.value,
        )
        assertEquals(listOf("session:fresh", "window:44:api", "session:slow"), targets.calls)
        // A failure without a message still leaves a readable error.
        targets.gate = null
        targets.failure = IllegalStateException()
        picker.newSession(host(), "anonymous", {})
        runCurrent()
        picker.drain(opened)
        assertEquals(PickerState(error = "The tile could not be added."), picker.state.value)
        f.finish()
    }

    @Test
    fun missingIdentityOrWorkspaceAndRefusedOpensAreVisibleErrors() = runTest {
        val f = CollectionFixture(this)
        val unloaded =
            TilePicker(
                RuntimeEnvironment.getApplication().resources,
                f.owner,
                Targets(),
                backgroundScope,
            )
        unloaded.pick(host(), session(), null)
        runCurrent()
        assertEquals("Load the workspace first", unloaded.state.value.error)
        f.owner.foregroundEntry()
        runCurrent()
        val picker =
            TilePicker(
                RuntimeEnvironment.getApplication().resources,
                f.owner,
                Targets(),
                backgroundScope,
            )
        picker.pick(host(), session().copy(identity = null), null)
        runCurrent()
        assertEquals("Refresh the session list first.", picker.state.value.error)
        f.repo.writeFailure = java.io.IOException()
        picker.pick(host(), session(), WindowSummary(2u, 0u, "shell", true))
        runCurrent()
        assertEquals("Workspace could not be saved. Retry.", picker.state.value.error)
        f.repo.writeFailure = null
        // A cancelled picker (its screen left composition) does not leave a stuck spinner.
        val scope = kotlinx.coroutines.CoroutineScope(coroutineContext + kotlinx.coroutines.Job())
        val leaving =
            TilePicker(
                RuntimeEnvironment.getApplication().resources,
                f.owner,
                Targets().apply { gate = CompletableDeferred() },
                scope,
            )
        leaving.newSession(host(), "x", {})
        runCurrent()
        assertTrue(leaving.state.value.pending)
        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        runCurrent()
        assertEquals(PickerState(), leaving.state.value)
        // Failed, refused and cancelled actions never publish an opened tile.
        assertEquals(
            listOf(null, null, null),
            listOf(unloaded, picker, leaving).map { it.opened.value },
        )
        f.finish()
    }

    @Test
    fun rebindingAnExistingTileInPlacePublishesOpenedWithoutRevealAndReportsRefusal() = runTest {
        val f = CollectionFixture(this)
        val window = snapshot().windows.single()
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = identity.toCore(),
                    windows = listOf(window, window.copy(id = 3u, name = "logs", active = false)),
                )
        }
        f.owner.foregroundEntry()
        runCurrent()
        f.owner.open(host(), session(42u), 2u)
        runCurrent()
        val first = f.repo.saved.tiles.single()
        val targets = Targets()
        val picker =
            TilePicker(
                RuntimeEnvironment.getApplication().resources,
                f.owner,
                targets,
                backgroundScope,
            )
        val opened = mutableListOf<OpenedTile>()
        picker.pick(
            host(),
            session(42u),
            WindowSummary(3u, 1u, "logs", false, "logs"),
            replaceTileId = first.id,
        )
        runCurrent()
        picker.drain(opened)
        assertEquals(listOf(OpenedTile(first.id, reveal = false)), opened)
        assertEquals(listOf(first.id to 3uL), f.repo.saved.tiles.map { it.id to it.windowId })
        // Creating a new session for a replacement tile also rebinds in place without reveal.
        targets.created = { CreatedWindow(session(44u), WindowSummary(4u, 0u, "dev", true, "dev")) }
        picker.newSession(host(), "dev", {}, replaceTileId = first.id)
        runCurrent()
        picker.drain(opened)
        assertEquals(OpenedTile(first.id, reveal = false), opened.last())
        assertEquals(
            listOf(Triple(first.id, 44uL, 4uL)),
            f.repo.saved.tiles.map { Triple(it.id, it.sessionId, it.windowId) },
        )
        // Rebinding a tile that was already closed surfaces the coordinator's refusal.
        picker.pick(
            host(),
            session(42u),
            WindowSummary(2u, 0u, "shell", true),
            replaceTileId = "gone",
        )
        runCurrent()
        assertEquals("That tile was closed.", picker.state.value.error)
        assertEquals(null, picker.opened.value)
        picker.dismissError()
        // Rebinding tile A by tapping a session header whose active window is already owned by
        // tile B is refused before retiring tile A, leaving tile A intact.
        f.owner.open(host(), session(42u), 2u)
        runCurrent()
        val second = f.repo.saved.tiles.last()
        val duplicateSession =
            session(42u)
                .copy(
                    windowList =
                        com.tntmux.core.connections.WindowList(
                            listOf(WindowSummary(2u, 0u, "shell", true, "shell")),
                        ),
                )
        picker.pick(host(), duplicateSession, null, replaceTileId = first.id)
        runCurrent()
        assertEquals(
            "That target already has a tile. Focus it in the collection.",
            picker.state.value.error,
        )
        assertEquals(listOf(first.id, second.id), f.repo.saved.tiles.map { it.id })
        assertEquals(44uL, f.repo.saved.tiles.first { it.id == first.id }.sessionId)
        picker.dismissError()
        // Creating a new window during a rebind into an attached session waits for %window-add on
        // the live owner before rebinding.
        val connection = f.raw.connections.last { it.snapshots.last().sessionId == 42uL }
        targets.created = { session ->
            CreatedWindow(session!!, WindowSummary(9u, 2u, "api", false, "api"))
        }
        picker.newWindow(host(), session(42u), "api", {}, replaceTileId = first.id)
        runCurrent()
        assertTrue("Waiting for %window-add before rebind", picker.state.value.pending)
        val created =
            window.copy(
                id = 9u,
                name = "api",
                active = false,
                panes = window.panes.map { it.copy(id = 109u) },
            )
        val last = connection.snapshots.last()
        connection.snapshots.clear()
        connection.snapshots.add(last.copy(windows = last.windows + created))
        f.raw.listeners
            .last()
            .onStructure(
                last.watermark + 1u,
                StructureEvent(StructureKind.WINDOW_ADD, null, 9u, null, "api", "window @9 added"),
            )
        advanceTimeBy(1_000)
        runCurrent()
        picker.drain(opened)
        assertEquals(PickerState(), picker.state.value)
        assertEquals(OpenedTile(first.id, reveal = false), opened.last())
        assertEquals(
            42uL to 9uL,
            f.repo.saved.tiles.first { it.id == first.id }.let { it.sessionId to it.windowId },
        )
        f.finish()
    }
}

private typealias PickerState = TilePicker.State

/** Record a completion and acknowledge it, as the current navigation does. */
private fun TilePicker.drain(into: MutableList<OpenedTile>) {
    opened.value?.let {
        into += it
        openedHandled(it)
    }
}
