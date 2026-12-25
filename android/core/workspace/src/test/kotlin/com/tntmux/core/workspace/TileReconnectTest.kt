package com.tntmux.core.workspace

import com.tntmux.core.connections.CreatedWindow
import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.SessionTrustHardFail
import com.tntmux.core.connections.SessionTrustRequired
import com.tntmux.core.connections.TmuxTargetService
import com.tntmux.core.connections.WindowList
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.connections.toCore
import com.tntmux.core.connections.userMessage
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.CollectionFixture
import com.tntmux.core.testing.firstContact
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.snapshot
import com.tntmux.core.testing.twoTileCollection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The reconnect sheet's choices and actions: a tile whose session or window has gone. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TileReconnectTest {
    // A tmux server restarted after a reboot: it has its own generation, and numbers sessions and
    // windows from 0 again.
    private val restarted = SessionTargetIdentity(456u, 200u, 201u)

    private fun window(id: ULong, name: String, active: Boolean = false) =
        WindowSummary(id, 0u, name, active, name)

    private fun listed(
        id: ULong,
        name: String,
        vararg windows: WindowSummary,
        generation: SessionTargetIdentity? = restarted,
    ) =
        SessionSummary(
            id,
            name,
            windows.size.toUInt(),
            0u,
            "now",
            generation,
            WindowList(windows.toList()),
            name,
        )

    private fun tile(
        id: String,
        session: ULong,
        window: ULong,
        sessionName: String?,
        windowName: String?,
        on: SavedHost = host(),
    ) =
        SavedTile(
            id,
            on.id,
            on.connectionFingerprint(),
            session,
            identity,
            window,
            sessionName = sessionName,
            windowName = windowName,
        )

    private fun saved(vararg tiles: SavedTile) = SavedCollection(tiles = tiles.toList())

    private fun was(saved: SavedCollection): (String) -> TileWas = { id ->
        saved.tiles.first { it.id == id }.let { TileWas(it.sessionName, it.windowName) }
    }

    @Test
    fun afterARebootEachGoneTileMatchesItsWindowByNameAndThoseWithAMatchReconnectInOneTap() {
        // a and b showed work's build and edit; c showed notes; f, another host's, has b's names.
        val before =
            saved(
                tile("a", 0u, 0u, "work", "build"),
                tile("b", 0u, 1u, "work", "edit"),
                tile("c", 1u, 2u, "notes", "vim"),
                tile("f", 0u, 1u, "work", "edit", host().copy(id = "other")),
            )
        // The restarted server's work has edit as @0 and build as @1: a stale tile's old numbers
        // are no one's now.
        val work = listed(0u, "work", window(0u, "edit"), window(1u, "build", active = true))
        val scratch = listed(1u, "scratch", window(2u, "zsh", active = true))
        val gone = setOf("a", "b", "c", "f")
        val a =
            reconnectChoices(
                "a",
                before,
                listOf(work, scratch),
                live = false,
                gone = gone,
                was = was(before),
            )
        assertEquals(ReconnectSuggestion.Window(work, work.windowList[1]), a.suggestion)
        assertEquals(
            listOf(
                ReconnectMatch("a", work, work.windowList[1]),
                ReconnectMatch("b", work, work.windowList[0]),
            ),
            a.all,
        )
        assertEquals(
            listOf(listOf(null, null), listOf(null)),
            a.sessions.map { s -> s.windows.map { it.tiledBy } },
        )
        assertEquals(listOf(work, scratch), a.sessions.map { it.session })
        assertEquals("work runs: no new session name to offer", "", a.newSessionName)
        // c's session is gone: it starts one of its name, which is free. With no match of its own
        // it offers no `all`.
        val c = reconnectChoices("c", before, listOf(work, scratch), false, gone, was(before))
        assertEquals(ReconnectSuggestion.NewSession("notes"), c.suggestion)
        assertEquals("notes", c.newSessionName)
        assertEquals(emptyList<ReconnectMatch>(), c.all)
        // Only gone tiles reconnect together: a tile that isn't gone offers no `all`, nor one with
        // a single match.
        assertEquals(
            emptyList<ReconnectMatch>(),
            reconnectChoices("a", before, listOf(work), false, setOf("b"), was(before)).all,
        )
        assertEquals(
            emptyList<ReconnectMatch>(),
            reconnectChoices("a", before, listOf(work), false, setOf("a"), was(before)).all,
        )
    }

    @Test
    fun aClosedWindowSuggestsANewOneOfItsNameInItsStillRunningSession() {
        val before = saved(tile("a", 4u, 7u, "work", "build"), tile("d", 4u, 8u, "work", "logs"))
        val work =
            listed(
                4u,
                "work",
                window(8u, "logs", active = true),
                window(9u, "edit"),
                generation = identity,
            )
        val choices = reconnectChoices("a", before, listOf(work), false, setOf("a"), was(before))
        assertEquals(ReconnectSuggestion.NewWindow(work, "build"), choices.suggestion)
        // d still shows logs: listed, not to choose.
        assertEquals(listOf("d", null), choices.sessions.single().windows.map { it.tiledBy })
        // With its window's name unknown (it showed the session's active one): the active window,
        // unless another tile shows it.
        val unnamed = saved(tile("a", 4u, 7u, "work", null), tile("d", 4u, 8u, "work", "logs"))
        assertNull(
            reconnectChoices("a", unnamed, listOf(work), false, setOf("a"), was(unnamed))
                .suggestion,
        )
        val active =
            listed(
                4u,
                "work",
                window(8u, "logs"),
                window(9u, "edit", active = true),
                generation = identity,
            )
        assertEquals(
            ReconnectSuggestion.Window(active, active.windowList[1]),
            reconnectChoices("a", unnamed, listOf(active), false, setOf("a"), was(unnamed))
                .suggestion,
        )
        // A window of its name another tile shows suggests nothing new: the list has it.
        val taken = saved(tile("a", 4u, 7u, "work", "logs"), tile("d", 4u, 8u, "work", "logs"))
        assertNull(
            reconnectChoices("a", taken, listOf(work), false, setOf("a"), was(taken)).suggestion,
        )
        // A blank window name is as unknown.
        val blankName = saved(tile("a", 4u, 7u, "work", ""), tile("d", 4u, 8u, "work", "logs"))
        assertEquals(
            ReconnectSuggestion.Window(active, active.windowList[1]),
            reconnectChoices("a", blankName, listOf(active), false, setOf("a"), was(blankName))
                .suggestion,
        )
    }

    @Test
    fun aTileWhoseOwnWindowStillRunsReattachesAndALiveOneSuggestsNothing() {
        val before = saved(tile("a", 4u, 7u, "work", "build"))
        val work =
            listed(
                4u,
                "work",
                window(7u, "build", active = true),
                window(9u, "edit"),
                generation = identity,
            )
        val closed =
            reconnectChoices(
                "a",
                before,
                listOf(work),
                live = false,
                gone = emptySet(),
                was = was(before),
            )
        assertEquals(ReconnectSuggestion.Reattach(work, work.windowList[0]), closed.suggestion)
        assertEquals(listOf(true, false), closed.sessions.single().windows.map { it.here })
        assertEquals(
            listOf<String?>(null, null),
            closed.sessions.single().windows.map { it.tiledBy },
        )
        assertNull(
            reconnectChoices(
                    "a",
                    before,
                    listOf(work),
                    live = true,
                    gone = emptySet(),
                    was = was(before),
                )
                .suggestion,
        )
    }

    @Test
    fun noServerStartsItsSessionAgainAndSharedOrUnknownNamesSuggestNoAll() {
        val before =
            saved(
                tile("a", 0u, 0u, "work", "build"),
                tile("b", 0u, 1u, "work", "build"),
                tile("e", 2u, 3u, " ", "x"),
            )
        assertEquals(
            ReconnectChoices(
                ReconnectSuggestion.NewSession("work"),
                emptyList(),
                emptyList(),
                "work",
            ),
            reconnectChoices("a", before, emptyList(), false, setOf("a", "b"), was(before)),
        )
        // Two gone tiles of the same names: either may take the window, but not both at once.
        val work = listed(0u, "work", window(1u, "build", active = true))
        val both = reconnectChoices("a", before, listOf(work), false, setOf("a", "b"), was(before))
        assertEquals(ReconnectSuggestion.Window(work, work.windowList[0]), both.suggestion)
        assertEquals(emptyList<ReconnectMatch>(), both.all)
        // A blank session name suggests nothing; a listing without its generation can't be opened,
        // so isn't listed.
        assertNull(
            reconnectChoices("e", before, listOf(work), false, setOf("e"), was(before)).suggestion,
        )
        assertEquals(
            emptyList<ReconnectSession>(),
            reconnectChoices(
                    "a",
                    before,
                    listOf(work.copy(identity = null)),
                    false,
                    setOf("a"),
                    was(before),
                )
                .sessions,
        )
        // A tile that never knew its names suggests nothing and offers no session name.
        val nameless = saved(tile("n", 0u, 0u, null, null))
        assertEquals(
            ReconnectChoices(
                null,
                emptyList(),
                listOf(
                    ReconnectSession(
                        work,
                        listOf(ReconnectWindow(work.windowList[0], null, false)),
                    ),
                ),
                "",
            ),
            reconnectChoices("n", nameless, listOf(work), false, setOf("n"), was(nameless)),
        )
    }

    private class Targets : TmuxTargetService {
        val calls = mutableListOf<String>()
        var made: CreatedWindow? = null
        var gate: CompletableDeferred<Unit>? = null
        var fail: Exception? = null

        override suspend fun newSession(host: SavedHost, name: String): CreatedWindow {
            calls += "session $name"
            gate?.await()
            fail?.let { throw it }
            return made!!
        }

        override suspend fun newWindow(
            host: SavedHost,
            session: SessionSummary,
            name: String,
        ): CreatedWindow {
            calls += "window ${session.id} $name"
            return made!!
        }
    }

    @Test
    fun theReconnectorListsTheHostsSessionsThenPointsTheTileWhereChosenKeepingItsPlace() = runTest {
        // a showed session 42; after a restart its host runs session 44 (window 9, build) and 45
        // (window 11, edit).
        val f =
            CollectionFixture(
                this,
                twoTileCollection().let { c ->
                    c.copy(
                        focusedTileId = "a",
                        tiles =
                            c.tiles.map {
                                it.copy(
                                    bounds = TileRect(0f, 0f, 300f, 200f),
                                    label = "ops",
                                    textSize = TileTextSize(13f, TerminalGrid(80, 24)),
                                )
                            },
                    )
                },
            )
        val base = snapshot().windows.single()
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = restarted.toCore(),
                    windows =
                        listOf(
                            when (id) {
                                44uL -> base.copy(id = 9u, name = "build")
                                else -> base.copy(id = 11u, name = "edit")
                            },
                        ),
                )
        }
        val work = listed(44u, "work", window(9u, "build", active = true))
        val logs = listed(45u, "logs", window(11u, "edit", active = true))
        var gate: CompletableDeferred<Unit>? = null
        var failure: Exception? = null
        f.sessionList = { listOf(work, logs) }
        val targets = Targets()
        val reconnector =
            TileReconnector(
                f.owner,
                SessionService { host ->
                    gate?.await()
                    failure?.let { throw it }
                    f.sessionList(host)
                },
                targets,
                backgroundScope,
            )
        f.owner.foregroundEntry()
        runCurrent()
        // Listing, then listed; a failure says why in the user's words, and Try again lists again.
        gate = CompletableDeferred()
        reconnector.open("a", host())
        assertEquals(ReconnectState("a", host()), reconnector.state.value)
        gate.complete(Unit)
        gate = null
        runCurrent()
        assertEquals(ReconnectListing.Listed(listOf(work, logs)), reconnector.state.value!!.listing)
        failure = SessionListFailure(SessionFailureKind.CONNECTION)
        reconnector.refresh()
        runCurrent()
        assertEquals(
            ReconnectListing.Failed(SessionFailureKind.CONNECTION.userMessage()),
            reconnector.state.value!!.listing,
        )
        failure = SessionTrustRequired(firstContact())
        reconnector.refresh()
        runCurrent()
        assertEquals(
            ReconnectListing.Failed(
                "This host's key must be checked first: choose Another host…, then this host.",
            ),
            reconnector.state.value!!.listing,
        )
        failure = IllegalStateException("private detail")
        reconnector.refresh()
        runCurrent()
        assertEquals(
            ReconnectListing.Failed("The sessions could not be listed."),
            reconnector.state.value!!.listing,
        )
        failure = null
        reconnector.refresh()
        runCurrent()
        // A window: the tile keeps its id, page, place, label, grid and text size, and shows the
        // new window; the sheet closes.
        reconnector.choose(ReconnectAction.Window("a", work, work.windowList[0]))
        assertTrue(reconnector.state.value!!.pending)
        // One action at a time.
        reconnector.choose(ReconnectAction.NewSession("a", "other"))
        runCurrent()
        assertNull(reconnector.state.value)
        assertEquals(emptyList<String>(), targets.calls)
        val a = f.repo.saved.tiles.first { it.id == "a" }
        assertEquals(listOf(44uL, 9uL), listOf(a.sessionId, a.windowId))
        assertEquals(restarted, a.identity)
        assertEquals(
            listOf(
                TileRect(0f, 0f, 300f, 200f),
                "ops",
                TerminalGrid(80, 24),
                TileTextSize(13f, TerminalGrid(80, 24)),
            ),
            listOf(a.bounds, a.label, a.grid, a.textSize),
        )
        assertEquals("build", a.windowName)
        assertTrue(f.owner.controller("a")!!.state.value is TerminalUiState.Live)
        // A new session made for it, and a new window: each opened in the tile.
        targets.made = CreatedWindow(logs, logs.windowList[0])
        reconnector.open("b", host())
        runCurrent()
        reconnector.choose(ReconnectAction.NewSession("b", "logs"))
        runCurrent()
        assertNull(reconnector.state.value)
        assertEquals(
            listOf(45uL, 11uL),
            f.repo.saved.tiles.first { it.id == "b" }.let { listOf(it.sessionId, it.windowId) },
        )
        reconnector.open("b", host())
        runCurrent()
        reconnector.choose(ReconnectAction.NewWindow("b", logs, "edit"))
        runCurrent()
        assertEquals(listOf("session logs", "window 45 edit"), targets.calls)
        // A window another tile shows already is refused, saying why; the sheet stays, ready for
        // another choice.
        reconnector.open("b", host())
        runCurrent()
        reconnector.choose(ReconnectAction.Window("b", work, work.windowList[0]))
        runCurrent()
        val refused = reconnector.state.value!!
        assertFalse(refused.pending)
        assertEquals(f.owner.state.value.error, refused.error)
        assertNotNull(refused.error)
        // Its own window again: rebound in place, keeping everything.
        reconnector.choose(ReconnectAction.Window("b", logs, logs.windowList[0]))
        runCurrent()
        assertNull(reconnector.state.value)
        assertEquals(
            listOf(45uL, 11uL),
            f.repo.saved.tiles.first { it.id == "b" }.let { listOf(it.sessionId, it.windowId) },
        )
        f.finish()
    }

    @Test
    fun reconnectingAllStopsAtTheFirstFailureSayingHowManyWereDone() = runTest {
        val f =
            CollectionFixture(
                this,
                twoTileCollection().copy(focusedTileId = "a"),
            )
        val base = snapshot().windows.single()
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = restarted.toCore(),
                    windows = listOf(base.copy(id = 9u, name = "build")),
                )
        }
        val work = listed(44u, "work", window(9u, "build", active = true))
        val targets = Targets().apply { fail = IllegalStateException("tmux refused the session") }
        val reconnector =
            TileReconnector(f.owner, SessionService { listOf(work) }, targets, backgroundScope)
        f.owner.foregroundEntry()
        runCurrent()
        reconnector.open("a", host())
        runCurrent()
        // Both to the same window: the first takes it, the second is refused.
        reconnector.choose(
            ReconnectAction.All(
                listOf(
                    ReconnectMatch("a", work, work.windowList[0]),
                    ReconnectMatch("b", work, work.windowList[0]),
                ),
            ),
        )
        runCurrent()
        val error = reconnector.state.value!!.error!!
        assertTrue(error, error.startsWith("1 of 2 reconnected."))
        assertEquals(9uL, f.repo.saved.tiles.first { it.id == "a" }.windowId)
        // A new session that tmux refuses says why; closing the sheet drops it, and later results
        // don't reopen it.
        reconnector.choose(ReconnectAction.NewSession("a", "x"))
        runCurrent()
        assertEquals("tmux refused the session", reconnector.state.value!!.error)
        reconnector.close()
        assertNull(reconnector.state.value)
        reconnector.refresh()
        runCurrent()
        assertNull(reconnector.state.value)
        f.finish()
    }

    @Test
    fun whatTheSheetNoLongerShowsGoesUnseenAndEachFailureSaysWhy() = runTest {
        val f =
            CollectionFixture(
                this,
                twoTileCollection().copy(focusedTileId = "a"),
            )
        val base = snapshot().windows.single()
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = restarted.toCore(),
                    windows = listOf(base.copy(id = 9u, name = "build")),
                )
        }
        val work = listed(44u, "work", window(9u, "build", active = true))
        var gate: CompletableDeferred<Unit>? = null
        var failure: Exception? = null
        val targets = Targets()
        val reconnector =
            TileReconnector(
                f.owner,
                SessionService {
                    gate?.await()
                    failure?.let { throw it }
                    listOf(work)
                },
                targets,
                backgroundScope,
            )
        // Nothing to choose with the sheet closed.
        reconnector.choose(ReconnectAction.NewSession("a", "x"))
        runCurrent()
        assertEquals(emptyList<String>(), targets.calls)
        f.owner.foregroundEntry()
        runCurrent()
        // A listing under way when the sheet closes is cancelled, and doesn't open it again.
        gate = CompletableDeferred()
        reconnector.open("a", host())
        runCurrent()
        reconnector.close()
        gate.complete(Unit)
        runCurrent()
        assertNull(reconnector.state.value)
        gate = null
        // Why listing failed, in the user's words.
        for ((thrown, said) in
            listOf(
                SessionTrustHardFail("h", 22u, "ssh-ed25519", listOf("old"), "new", false) to
                    "This host's key must be checked first: choose Another host…, then this host.",
                IllegalStateException() to "The sessions could not be listed.",
            )) {
            failure = thrown
            reconnector.open("a", host())
            runCurrent()
            assertEquals(ReconnectListing.Failed(said), reconnector.state.value!!.listing)
        }
        failure = null
        // A choice under way when the sheet closes finishes unseen.
        targets.fail = IllegalStateException()
        targets.gate = CompletableDeferred()
        reconnector.open("a", host())
        runCurrent()
        reconnector.choose(ReconnectAction.NewSession("a", "x"))
        runCurrent()
        reconnector.close()
        targets.gate!!.complete(Unit)
        runCurrent()
        assertNull(reconnector.state.value)
        // One at a time across every tile: opened again meanwhile, for this tile or another, the
        // sheet waits for it. This
        // tile's sheet shows its result; another's can act once it is done.
        targets.gate = CompletableDeferred()
        reconnector.open("a", host())
        runCurrent()
        reconnector.choose(ReconnectAction.NewSession("a", "x"))
        runCurrent()
        reconnector.close()
        reconnector.open("b", host())
        runCurrent()
        assertTrue(reconnector.state.value!!.pending)
        reconnector.choose(ReconnectAction.NewSession("b", "y"))
        runCurrent()
        targets.gate!!.complete(Unit)
        runCurrent()
        assertEquals(
            ReconnectState("b", host(), ReconnectListing.Listed(listOf(work))),
            reconnector.state.value,
        )
        targets.gate = CompletableDeferred()
        reconnector.choose(ReconnectAction.NewSession("b", "x"))
        runCurrent()
        reconnector.close()
        reconnector.open("b", host())
        runCurrent()
        assertTrue(reconnector.state.value!!.pending)
        targets.gate!!.complete(Unit)
        runCurrent()
        // A failure with no words of its own still says what failed.
        assertEquals(
            ReconnectState(
                "b",
                host(),
                ReconnectListing.Listed(listOf(work)),
                error = "The tile could not be reconnected.",
            ),
            reconnector.state.value,
        )
        assertEquals(List(3) { "session x" }, targets.calls)
        // A tile closed meanwhile: nothing is made for it, and the sheet says why.
        targets.gate = null
        f.owner.closeTile("b")
        runCurrent()
        reconnector.choose(ReconnectAction.NewSession("b", "x"))
        runCurrent()
        assertEquals(TILE_CLOSED, reconnector.state.value!!.error)
        val untiled = listed(46u, "spare", window(12u, "spare", active = true))
        reconnector.choose(ReconnectAction.Window("b", untiled, untiled.windowList[0]))
        runCurrent()
        assertEquals(TILE_CLOSED, reconnector.state.value!!.error)
        assertEquals(List(3) { "session x" }, targets.calls)
        f.finish()
    }
}
