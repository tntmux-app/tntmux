package com.tntmux.feature.desktop

import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.WindowList
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.ui.windowsText
import com.tntmux.core.workspace.ReconnectAction
import com.tntmux.core.workspace.ReconnectMatch
import com.tntmux.core.workspace.ReconnectSession
import com.tntmux.core.workspace.ReconnectTiles
import com.tntmux.core.workspace.TargetLoss
import com.tntmux.core.workspace.TileWas
import com.tntmux.core.workspace.reconnectChoices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ReconnectRowsTest {
    private val resources = RuntimeEnvironment.getApplication().resources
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
    fun theSheetSaysWhatWentThenOffersAllTheSuggestionAndEachSessionOverItsWindows() {
        // After a reboot: a and b gone (work's build and edit), g already on the new server's
        // scratch, zsh.
        val before =
            saved(
                tile("a", 0u, 0u, "work", "build"),
                tile("b", 0u, 1u, "work", "edit"),
                tile("g", 1u, 2u, "scratch", "zsh").copy(identity = restarted),
            )
        val work = listed(0u, "work", window(0u, "edit"), window(1u, "build", active = true))
        val blank = WindowSummary(3u, 4u, "", false)
        val scratch = listed(1u, "scratch", window(2u, "zsh", active = true), blank)
        val choices =
            reconnectChoices(
                "a",
                before,
                listOf(work, scratch),
                false,
                setOf("a", "b"),
                was(before),
            )
        val (edit, build) = work.windowList
        val rows = resources.reconnectRows("a", choices, mapOf("a" to "build", "g" to "logs"))
        assertEquals(
            listOf(
                // Named by their titles, else their windows' names.
                ReconnectRow(
                    ReconnectRowKind.ALL,
                    "Reconnect all 2 tiles by name",
                    "Each to its session and window names: “build”, “edit”",
                    ReconnectAction.All(
                        listOf(ReconnectMatch("a", work, build), ReconnectMatch("b", work, edit)),
                    ),
                ),
                ReconnectRow(
                    ReconnectRowKind.SUGGESTED,
                    "work › build",
                    "Same session and window names",
                    ReconnectAction.Window("a", work, build),
                ),
                // A session's tap takes its active window, unless a tile shows it.
                ReconnectRow(
                    ReconnectRowKind.SESSION,
                    "work",
                    resources.windowsText(work.windows),
                    ReconnectAction.Window("a", work, build),
                ),
                ReconnectRow(
                    ReconnectRowKind.WINDOW,
                    "edit",
                    null,
                    ReconnectAction.Window("a", work, edit),
                ),
                ReconnectRow(
                    ReconnectRowKind.WINDOW,
                    "build",
                    "Active",
                    ReconnectAction.Window("a", work, build),
                ),
                ReconnectRow(
                    ReconnectRowKind.SESSION,
                    "scratch",
                    resources.windowsText(scratch.windows),
                    null,
                ),
                ReconnectRow(ReconnectRowKind.WINDOW, "zsh", "In “logs”", null),
                // A window with no name is its number.
                ReconnectRow(
                    ReconnectRowKind.WINDOW,
                    "Window 4",
                    null,
                    ReconnectAction.Window("a", scratch, blank),
                ),
            ),
            rows,
        )
        // A tile with no title yet; a session listed by its name alone.
        assertEquals("In “another tile”", resources.reconnectRows("a", choices, emptyMap())[6].note)
        val unnamed = scratch.copy(displayName = "")
        assertEquals(
            "scratch",
            resources
                .reconnectRows(
                    "a",
                    choices.copy(sessions = listOf(ReconnectSession(unnamed, emptyList()))),
                    emptyMap(),
                )
                .last()
                .label,
        )
        // Its own window still running: the Reattach row, which rebinds it as any choice does; its
        // row can be chosen too.
        val mine = saved(tile("a", 4u, 7u, "work", "build"))
        val running =
            listed(
                4u,
                "work",
                window(7u, "build", active = true),
                window(9u, "edit"),
                generation = identity,
            )
        val (ownBuild, ownEdit) = running.windowList
        assertEquals(
            listOf(
                ReconnectRow(
                    ReconnectRowKind.SUGGESTED,
                    "Reattach to work › build",
                    "Its window is still running",
                    ReconnectAction.Window("a", running, ownBuild),
                ),
                ReconnectRow(
                    ReconnectRowKind.SESSION,
                    "work",
                    resources.windowsText(running.windows),
                    ReconnectAction.Window("a", running, ownBuild),
                ),
                ReconnectRow(
                    ReconnectRowKind.WINDOW,
                    "build",
                    "This tile's",
                    ReconnectAction.Window("a", running, ownBuild),
                ),
                ReconnectRow(
                    ReconnectRowKind.WINDOW,
                    "edit",
                    null,
                    ReconnectAction.Window("a", running, ownEdit),
                ),
            ),
            resources.reconnectRows(
                "a",
                reconnectChoices("a", mine, listOf(running), false, emptySet(), was(mine)),
                emptyMap(),
            ),
        )
        // A live tile: no suggestion, and its own window is shown here, not to choose. A new
        // window, a new session.
        assertEquals(
            listOf(
                ReconnectRow(
                    ReconnectRowKind.SESSION,
                    "work",
                    resources.windowsText(running.windows),
                    null,
                ),
                ReconnectRow(ReconnectRowKind.WINDOW, "build", "Shown here", null),
                ReconnectRow(
                    ReconnectRowKind.WINDOW,
                    "edit",
                    null,
                    ReconnectAction.Window("a", running, ownEdit),
                ),
            ),
            resources.reconnectRows(
                "a",
                reconnectChoices("a", mine, listOf(running), true, emptySet(), was(mine)),
                emptyMap(),
            ),
        )
        val one = listed(4u, "work", window(9u, "edit"), generation = identity)
        assertEquals(
            ReconnectRow(
                ReconnectRowKind.SUGGESTED,
                "New window “build” in work",
                "Its session runs, without its window",
                ReconnectAction.NewWindow("a", one, "build"),
            ),
            resources
                .reconnectRows(
                    "a",
                    reconnectChoices("a", mine, listOf(one), false, setOf("a"), was(mine)),
                    emptyMap(),
                )
                .first(),
        )
        assertEquals(
            listOf(
                ReconnectRow(
                    ReconnectRowKind.SUGGESTED,
                    "Start session “work”",
                    "No session of its name is running",
                    ReconnectAction.NewSession("a", "work"),
                ),
            ),
            resources.reconnectRows(
                "a",
                reconnectChoices("a", mine, emptyList(), false, setOf("a"), was(mine)),
                emptyMap(),
            ),
        )
        // The line under its title: its host, and what went, by name where known.
        assertEquals(
            listOf(
                "devbox · session “work” is gone",
                "devbox · its session is gone",
                "devbox · window “build” is gone",
                "devbox · its window is gone",
                "devbox",
            ),
            listOf(
                resources.reconnectStatus("devbox", TargetLoss.SESSION, TileWas("work", "build")),
                resources.reconnectStatus("devbox", TargetLoss.SESSION, TileWas(" ", null)),
                resources.reconnectStatus("devbox", TargetLoss.WINDOW, TileWas("work", "build")),
                resources.reconnectStatus("devbox", TargetLoss.WINDOW, TileWas("work", "")),
                resources.reconnectStatus("devbox", null, TileWas("work", "build")),
            ),
        )
        // The desktop's names for each tile: none yet for one it hasn't drawn.
        val tiles = ReconnectTiles(was = mapOf("a" to TileWas("work", "build")))
        assertEquals(
            TileWas("work", "build") to TileWas(null, null),
            tiles.named("a") to tiles.named("z"),
        )
        // The desktop publishes them each frame: an equal one is no change for the sheet.
        assertEquals(tiles, ReconnectTiles(was = mapOf("a" to TileWas("work", "build"))))
        assertEquals(tiles.hashCode(), tiles.copy().hashCode())
        assertNotEquals(tiles, tiles.copy(live = setOf("a")))
        assertTrue(tiles.toString().startsWith("ReconnectTiles("))
    }
}
