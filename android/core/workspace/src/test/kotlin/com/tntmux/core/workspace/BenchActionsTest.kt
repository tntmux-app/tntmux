package com.tntmux.core.workspace

import com.tntmux.core.connections.WindowList
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.model.withTileBounds
import com.tntmux.core.testing.CollectionFixture
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.session
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.ffi.WindowGrid
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BenchActionsTest {
    @Test
    fun benchLayoutSavesTheDesktopAndSendsEachNamedGridToItsOwner() = runTest {
        // Desktop holds a (window 2), b (window 3), c (window 4, not in the layout), and d (no
        // window yet).
        val initial =
            twoTileCollection().let { saved ->
                saved.copy(
                    tiles =
                        saved.tiles +
                            SavedTile(
                                "c",
                                host().id,
                                host().connectionFingerprint(),
                                44u,
                                identity,
                                4u,
                                9u,
                                TerminalGrid(80, 24),
                            ) +
                            SavedTile(
                                "d",
                                host().id,
                                host().connectionFingerprint(),
                                45u,
                                identity,
                            ),
                )
            }
        val f = CollectionFixture(this, initial)
        fun layout(grid: TerminalGrid) =
            BenchLayout(
                DesktopViewport(5f, 6f, 0.5f),
                3u,
                true,
                mapOf(3uL to BenchTile(TileRect(0f, 0f, 500f, 400f), grid, 12f)),
            )
        f.owner.retryLoad()
        runCurrent()
        // Loaded but not connected: no owner takes the grid yet, and the save still lands.
        assertTrue(
            f.owner.applyBenchLayout(layout(TerminalGrid(70, 30))).also { runCurrent() }.await(),
        )
        val saved = f.repo.saved
        assertEquals(DesktopViewport(5f, 6f, 0.5f), saved.viewport)
        assertEquals(
            Triple(
                TileRect(0f, 0f, 500f, 400f),
                TerminalGrid(70, 30),
                TileTextSize(12f, TerminalGrid(70, 30)),
            ),
            saved.tiles.single { it.id == "b" }.let { Triple(it.bounds, it.grid, it.textSize) },
        )
        assertEquals("b", saved.focusedTileId)
        assertEquals("b", saved.fullscreenTileId)
        assertEquals(
            "raising b only places legacy tiles",
            initial.withTileBounds().tiles.single { it.id == "a" },
            saved.tiles.single { it.id == "a" },
        )
        assertEquals(TerminalGrid(80, 24), saved.tiles.single { it.id == "c" }.grid)
        f.owner.foregroundEntry()
        runCurrent()
        assertTrue(f.owner.controller("b")!!.state.value is TerminalUiState.Live)
        // Connected: the owner sends the named tile's new grid; c keeps its own.
        val connected =
            f.owner.applyBenchLayout(layout(TerminalGrid(90, 35))).also { runCurrent() }.await()
        assertTrue(f.owner.state.value.error, connected)
        advanceTimeBy(500)
        runCurrent()
        val b = f.raw.connections.first { it.snapshots.first().sessionId == 43uL }
        assertEquals(
            WindowGrid(90u, 35u),
            b.windowSizes.last { it.first == 3uL }.second,
        )
        assertTrue(
            f.raw.connections
                .first { it.snapshots.first().sessionId == 44uL }
                .windowSizes
                .none {
                    it.second == WindowGrid(90u, 35u)
                },
        )
        f.finish()
    }

    @Test
    fun benchLayoutNamingAMissingWindowChangesNothing() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.owner.retryLoad()
        runCurrent()
        val before = f.repo.saved
        val refused =
            f.owner.applyBenchLayout(
                BenchLayout(
                    DesktopViewport(),
                    null,
                    false,
                    mapOf(9uL to BenchTile(TileRect(), TerminalGrid(80, 24), 10f)),
                ),
            )
        runCurrent()
        assertFalse(refused.await())
        assertEquals(before, f.repo.saved)
        assertEquals("A layout window has no tile on the desktop", f.owner.state.value.error)
        f.finish()
    }

    @Test
    fun benchSeedOpensEveryWindowOfANamedSessionAndClosesOthers() = runTest {
        val f = CollectionFixture(this, SavedCollection())
        val listed =
            session(50u)
                .copy(
                    windowList =
                        WindowList(
                            listOf(
                                WindowSummary(2u, 0u, "w0", true, "w0"),
                                WindowSummary(3u, 1u, "w1", false, "w1"),
                                WindowSummary(4u, 2u, "w2", false, "w2"),
                            ),
                        ),
                )
        f.sessionList = { listOf(session(51u).copy(name = "other"), listed) }
        f.owner.retryLoad()
        runCurrent()
        assertTrue(async { f.owner.benchSeed("Host", "session") }.also { runCurrent() }.await())
        assertEquals(listOf(2uL, 3uL, 4uL), f.repo.saved.tiles.map { it.windowId })
        // Seeding again by address reuses the tiles.
        assertTrue(
            async { f.owner.benchSeed(host().address, "session") }.also { runCurrent() }.await(),
        )
        val first = f.repo.saved.tiles.associate { it.windowId to it.id }
        assertEquals(3, first.size)
        // A restarted tmux server reuses the session and window ids, and has lost window 4. Its
        // windows rebind the old tiles; window 4's tile closes last. A close that fails fails the
        // seed, and the next seed retries it.
        val restarted = SessionTargetIdentity(124u, 200u, 201u)
        f.sessionList = {
            listOf(
                listed.copy(
                    identity = restarted,
                    windowList = WindowList(listed.windowList.take(2)),
                ),
            )
        }
        f.repo.failWrite = { old, new -> new.tiles.size < old.tiles.size }
        assertFalse(async { f.owner.benchSeed("Host", "session") }.also { runCurrent() }.await())
        f.repo.failWrite = null
        val rebound = f.repo.saved.tiles
        assertEquals(first.values.toSet(), rebound.map { it.id }.toSet())
        assertEquals(
            listOf(124uL, 124uL, 123uL),
            listOf(2uL, 3uL, 4uL).map { window ->
                rebound.single { it.windowId == window }.identity.serverPid
            },
        )
        assertTrue(async { f.owner.benchSeed("Host", "session") }.also { runCurrent() }.await())
        assertEquals(
            setOf(first.getValue(2u), first.getValue(3u)),
            f.repo.saved.tiles.map { it.id }.toSet(),
        )
        f.finish()
    }

    @Test
    fun benchSeedReusesMatchingTilesAndClosesOtherHostsAndServers() = runTest {
        val f =
            CollectionFixture(
                this,
                twoTileCollection().let { saved ->
                    saved.copy(
                        tiles =
                            listOf(
                                SavedTile(
                                    "s",
                                    host().id,
                                    host().connectionFingerprint(),
                                    46u,
                                    identity,
                                ),
                                SavedTile(
                                    "c",
                                    host().id,
                                    host().connectionFingerprint(),
                                    44u,
                                    SessionTargetIdentity(123u, 999u, 101u),
                                    3u,
                                    9u,
                                    TerminalGrid(80, 24),
                                ),
                                SavedTile(
                                    "x",
                                    "other-host",
                                    host().copy(id = "other-host").connectionFingerprint(),
                                    45u,
                                    identity,
                                    2u,
                                    10u,
                                    TerminalGrid(80, 24),
                                ),
                            ) + saved.tiles,
                    )
                },
            )
        val listed =
            session(42u)
                .copy(
                    windowList =
                        WindowList(
                            listOf(
                                WindowSummary(2u, 0u, "w0", true, "w0"),
                                WindowSummary(3u, 1u, "w1", false, "w1"),
                            ),
                        ),
                )
        f.sessionList = { listOf(listed) }
        f.owner.retryLoad()
        runCurrent()
        assertTrue(async { f.owner.benchSeed("Host", "session") }.also { runCurrent() }.await())
        assertEquals(listOf("a", "b"), f.repo.saved.tiles.map { it.id }.sorted())
        f.finish()
    }

    @Test
    fun benchSeedRefusesUnknownNamesAndStopsAtTheFirstFailure() = runTest {
        val f = CollectionFixture(this, SavedCollection())
        val unlisted =
            session(52u)
                .copy(
                    identity = null,
                    name = "unlisted",
                    windowList =
                        WindowList(
                            listOf(
                                WindowSummary(2u, 0u, "w0", true, "w0"),
                                WindowSummary(3u, 1u, "w1", false, "w1"),
                            ),
                        ),
                )
        f.sessionList = { listOf(session(50u), unlisted) }
        f.owner.retryLoad()
        runCurrent()
        assertEquals("no tiles\n", BenchCommands.tiles(f.owner))
        assertEquals(
            "No saved host by that name",
            runCatching { f.owner.benchSeed("Elsewhere", "session") }.exceptionOrNull()?.message,
        )
        assertEquals(
            "No session by that name",
            runCatching { f.owner.benchSeed("Host", "missing") }.exceptionOrNull()?.message,
        )
        assertEquals(
            "Refresh the session listing before opening",
            runCatching { f.owner.benchSeed("Host", "unlisted") }.exceptionOrNull()?.message,
        )
        // A session without windows opens nothing.
        assertTrue(async { f.owner.benchSeed("Host", "session") }.also { runCurrent() }.await())
        assertTrue(f.repo.saved.tiles.isEmpty())
        assertEquals("no tiles\n", BenchCommands.tiles(f.owner))
        // A window that fails to open stops the seed before the next one.
        f.sessionList = { listOf(unlisted.copy(identity = identity, name = "windows")) }
        f.repo.failWrite = { old, new -> new.tiles.size > old.tiles.size }
        assertFalse(async { f.owner.benchSeed("Host", "windows") }.also { runCurrent() }.await())
        f.repo.failWrite = null
        assertTrue(f.repo.saved.tiles.isEmpty())
        f.repo.writeFailure = IOException("disk full")
        assertFalse(async { f.owner.benchSeed("Host", "windows") }.also { runCurrent() }.await())
        f.repo.writeFailure = null
        f.finish()
    }

    @Test
    fun benchActionsRunTheScreensCommandsAndTilesListIdsAndStatesOnly() = runTest {
        val f =
            CollectionFixture(
                this,
                twoTileCollection().let { saved ->
                    saved.copy(
                        tiles =
                            saved.tiles.map {
                                if (it.id == "b")
                                    it.copy(
                                        sessionName = "secret-session",
                                        windowName = "secret-window",
                                        label = "secret",
                                    )
                                else it
                            } +
                                SavedTile(
                                    "d",
                                    host().id,
                                    host().connectionFingerprint(),
                                    45u,
                                    identity,
                                ),
                    )
                },
            )
        assertEquals("workspace not loaded\n", BenchCommands.tiles(f.owner))
        assertEquals(
            "Unknown tile",
            runCatching { BenchAction.Focus("b").run(f.owner) }.exceptionOrNull()?.message,
        )
        f.owner.retryLoad()
        runCurrent()
        assertEquals(
            "a window=2 state=offline grid=80x24\n" +
                "b window=3 state=offline grid=80x24\n" +
                "d window=- state=offline grid=-\n",
            BenchCommands.tiles(f.owner),
        )
        f.owner.closeTile("d")
        runCurrent()
        f.owner.foregroundEntry()
        runCurrent()
        assertTrue(
            BenchCommands.tiles(f.owner).contains("b window=3 state=Live grid=80x24\n"),
        )
        suspend fun run(action: BenchAction) = async {
            action.run(f.owner)
        }
            .also { runCurrent() }
            .await()
        assertTrue(run(BenchAction.Focus(null)))
        assertNull(f.repo.saved.focusedTileId)
        assertTrue(run(BenchAction.Focus("b")))
        assertEquals("b", f.repo.saved.focusedTileId)
        assertTrue(run(BenchAction.Fullscreen("b")))
        assertEquals("b", f.repo.saved.fullscreenTileId)
        assertTrue(run(BenchAction.Fullscreen(null)))
        assertNull(f.repo.saved.fullscreenTileId)
        assertTrue(run(BenchAction.Window("b", 3u)))
        assertFalse("window 9 is not in b's catalog", run(BenchAction.Window("b", 9u)))
        assertTrue(
            run(
                BenchAction.Layout(
                    BenchLayout(DesktopViewport(1f, 1f, 1f), null, false, emptyMap()),
                ),
            ),
        )
        val placed = f.repo.saved
        for (action in
            listOf(
                BenchAction.Focus("missing"),
                BenchAction.Fullscreen("missing"),
                BenchAction.Window("missing", 2u),
            )) {
            assertEquals(
                "Unknown tile",
                runCatching { action.run(f.owner) }.exceptionOrNull()?.message,
            )
        }
        assertEquals(placed, f.repo.saved)
        // A seed leaves the desktop holding only the seeded session's windows.
        f.sessionList = { listOf(session(50u)) }
        assertTrue(run(BenchAction.Seed("Host", "session")))
        assertEquals("no tiles\n", BenchCommands.tiles(f.owner))
        assertTrue(f.repo.saved.tiles.isEmpty())
        f.finish()
    }
}
