package com.tntmux.core.workspace

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.MAX_SESSION_COLORS
import com.tntmux.core.model.SessionBarColor
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.model.withTileBounds
import com.tntmux.core.testing.host
import com.tntmux.core.testing.navigationCollection
import com.tntmux.core.testing.twoTileCollection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class CollectionEditsTest {
    private val placed = twoTileCollection().withTileBounds()

    @Test
    fun labelsAndTileColorsEditOnlyTheirTileAndRefuseAClosedOne() {
        val labeled = twoTileCollection().withLabel("a", "  build  ")
        assertEquals("build", labeled.tiles.single { it.id == "a" }.label)
        assertNull(labeled.tiles.single { it.id == "b" }.label)
        assertNull(labeled.withLabel("a", " ").tiles.single { it.id == "a" }.label)
        val colored = twoTileCollection().withTileColor("b", "#112233")
        assertEquals("#112233", colored.tiles.single { it.id == "b" }.barColor)
        assertNull(colored.withTileColor("b", null).tiles.single { it.id == "b" }.barColor)
        for (edit in
            listOf(
                { twoTileCollection().withLabel("gone", "x") },
                { twoTileCollection().withTileColor("gone", null) },
            )) assertEquals(
            TILE_CLOSED,
            assertThrows(IllegalArgumentException::class.java) { edit() }.message,
        )
    }

    @Test
    fun aSessionColorNamesEachOfItsTilesAndMakesRoomOnlyFromRemovedHosts() {
        val hostId = host().id
        // Both tiles show session 42, so both remember its name.
        val shared = navigationCollection()
        val colored = shared.withSessionColor("a", hostId, "work", "#abcdef", known = null)
        assertEquals(listOf("work", "work"), colored.tiles.map { it.sessionName })
        assertEquals(listOf(SessionBarColor(hostId, "work", "#abcdef")), colored.sessionColors)
        // A new color replaces the session's own, and null clears it.
        assertEquals(
            listOf(SessionBarColor(hostId, "work", "#000000")),
            colored.withSessionColor("a", hostId, "work", "#000000", null).sessionColors,
        )
        assertEquals(
            emptyList<SessionBarColor>(),
            colored.withSessionColor("a", hostId, "work", null, null).sessionColors,
        )
        // Once full, a new color is refused unless a removed host's colors make room.
        val full =
            shared.copy(
                sessionColors =
                    List(MAX_SESSION_COLORS) { SessionBarColor("gone", "s$it", "#111111") },
            )
        for (known in listOf(null, setOf(hostId, "gone"))) {
            assertEquals(
                "Too many session colors. Clear one first.",
                assertThrows(IllegalArgumentException::class.java) {
                        full.withSessionColor("a", hostId, "work", "#abcdef", known)
                    }
                    .message,
            )
        }
        assertEquals(
            listOf(SessionBarColor(hostId, "work", "#abcdef")),
            full
                .withSessionColor("a", hostId, "work", "#abcdef", known = setOf(hostId))
                .sessionColors,
        )
        // Clearing never needs room.
        assertEquals(
            full.sessionColors,
            full.withSessionColor("a", hostId, "work", null, null).sessionColors,
        )
    }

    @Test
    fun aRenamedSessionKeepsItsColorUnderItsNewName() {
        val hostId = host().id
        val saved =
            twoTileCollection()
                .copy(
                    sessionColors =
                        listOf(
                            SessionBarColor(hostId, "old", "#123456"),
                            SessionBarColor(hostId, "new", "#654321"),
                            SessionBarColor("other", "old", "#999999"),
                        ),
                )
        val renamed = saved.withSessionRenamed(setOf("a"), "old", "new")
        assertEquals("new", renamed.tiles.single { it.id == "a" }.sessionName)
        assertNull(renamed.tiles.single { it.id == "b" }.sessionName)
        assertEquals(
            listOf(
                SessionBarColor("other", "old", "#999999"),
                SessionBarColor(hostId, "new", "#123456"),
            ),
            renamed.sessionColors,
        )
        // A name the collection can't keep drops the color with it.
        val unnamed = saved.withSessionRenamed(setOf("a"), "old", " ")
        assertNull(unnamed.tiles.single { it.id == "a" }.sessionName)
        assertEquals(
            listOf(
                SessionBarColor(hostId, "new", "#654321"),
                SessionBarColor("other", "old", "#999999"),
            ),
            unnamed.sessionColors,
        )
        // With the session's tiles gone, nothing changes.
        assertSame(saved, saved.withSessionRenamed(setOf("gone"), "old", "new"))
    }

    @Test
    fun boundsMoveATileAndGridsChangeOnlyOneStillWhereTheEditStarted() {
        val bounds = TileRect(10f, 20f, 300f, 200f)
        val moved = twoTileCollection().withBounds("b", bounds, null)
        assertEquals(placed.tiles.single { it.id == "a" }, moved.tiles.single { it.id == "a" })
        assertEquals(bounds, moved.tiles.single { it.id == "b" }.bounds)
        assertEquals(placed.viewport, moved.viewport)
        val panned = DesktopViewport(140f, -60f, 1.5f)
        val movedWithViewport = twoTileCollection().withBounds("b", bounds, panned)
        assertEquals(bounds, movedWithViewport.tiles.single { it.id == "b" }.bounds)
        assertEquals(panned, movedWithViewport.viewport)
        assertEquals(
            "Tile closed",
            assertThrows(IllegalArgumentException::class.java) {
                    placed.withBounds("gone", bounds, panned)
                }
                .message,
        )
        val start = placed.tiles.single { it.id == "a" }.bounds!!
        val grid = TerminalGrid(100, 30)
        val resized =
            twoTileCollection().withResize("a", start, bounds, TileGridResize(bounds, grid, 12f))
        resized.tiles
            .single { it.id == "a" }
            .run {
                assertEquals(bounds, this.bounds)
                assertEquals(grid, this.grid)
                assertEquals(TileTextSize(12f, grid), textSize)
            }
        // A resize that keeps the grid keeps it, without a text size.
        resized
            .withResize("a", bounds, start, null)
            .tiles
            .single { it.id == "a" }
            .run {
                assertEquals(start, this.bounds)
                assertEquals(grid, this.grid)
                assertNull(textSize)
            }
        val scaled = resized.withScaledGrid("a", bounds, TerminalGrid(50, 10))
        scaled.tiles
            .single { it.id == "a" }
            .run {
                assertEquals(bounds, this.bounds)
                assertEquals(TerminalGrid(50, 10), this.grid)
                assertNull(textSize)
            }
        for (edit in
            listOf(
                { placed.withResize("a", bounds, bounds, null) },
                { placed.withScaledGrid("a", bounds, grid) },
            )) assertEquals(
            "Tile changed during resizing. Try again.",
            assertThrows(IllegalStateException::class.java) { edit() }.message,
        )
    }

    @Test
    fun theViewportUpdatesTheDesktopCameraAndCanLeaveFullscreen() {
        val viewport = DesktopViewport(5f, 6f, 2f)
        val fullscreen = twoTileCollection().withFullscreen("b")
        val kept = fullscreen.withViewport(viewport, restoreDesktop = false)
        assertEquals(viewport, kept.viewport)
        assertEquals("b", kept.fullscreenTileId)
        assertNull(fullscreen.withViewport(viewport, restoreDesktop = true).fullscreenTileId)
    }

    @Test
    fun fullscreenRaisesItsTileAndAWindowsOwnerTakesItOnlyFromFullscreen() {
        val fullscreen = twoTileCollection().withFullscreen("a")
        assertEquals("a", fullscreen.fullscreenTileId)
        assertEquals("a", fullscreen.focusedTileId)
        assertEquals("a", fullscreen.tiles.last().id)
        assertNull(fullscreen.withFullscreen(null).fullscreenTileId)
        assertEquals("b", fullscreen.withWindowOwnerShown("b").fullscreenTileId)
        twoTileCollection().withWindowOwnerShown("a").run {
            assertEquals("a", focusedTileId)
            assertNull(fullscreenTileId)
        }
    }

    @Test
    fun closedTilesTakeTheirFocusAndFullscreenWithThem() {
        val fullscreen = twoTileCollection().withFullscreen("b")
        fullscreen.withoutTiles(setOf("b")).run {
            assertEquals(listOf("a"), tiles.map { it.id })
            assertEquals(placed.tiles.single { it.id == "a" }.bounds, tiles.single().bounds)
            assertNull(focusedTileId)
            assertNull(fullscreenTileId)
        }
        fullscreen.withoutTiles(setOf("a")).run {
            assertEquals("b", focusedTileId)
            assertEquals("b", fullscreenTileId)
        }
    }

    @Test
    fun anOpenedTileReplacesItsIdAndResumesTheWorkspace() {
        val saved = twoTileCollection().withFullscreen("b").copy(autoResume = false)
        val reopened = saved.tiles.single { it.id == "a" }.copy(sessionId = 99u, bounds = null)
        saved.withOpened(reopened).run {
            assertEquals(listOf("b", "a"), tiles.map { it.id })
            assertEquals(99uL, tiles.last().sessionId)
            assertEquals(TileRect(32f, 32f), tiles.last().bounds)
            assertEquals("a", focusedTileId)
            assertNull(fullscreenTileId)
            assertEquals(true, autoResume)
        }
    }

    @Test
    fun anotherWindowsTileKeepsNoneOfItsSourcesOwnLook() {
        val source =
            placed.tiles
                .single { it.id == "a" }
                .copy(
                    paneId = 5u,
                    textSize = TileTextSize(12f, TerminalGrid(80, 24)),
                    windowName = "vim",
                    label = "mine",
                    barColor = "#123456",
                    sessionName = "work",
                )
        val tile = source.forWindow("c", 9u, " logs ")
        assertEquals(
            source.copy(
                id = "c",
                windowId = 9u,
                paneId = null,
                grid = null,
                bounds = null,
                textSize = null,
                windowName = "logs",
                label = null,
                barColor = null,
            ),
            tile,
        )
        twoTileCollection().withFullscreen("b").withWindowTile(tile).run {
            assertEquals(listOf("a", "b", "c"), tiles.map { it.id })
            // The third tile lands two steps down and right.
            assertEquals(TileRect(64f, 64f), tiles.last().bounds)
            assertEquals("c", focusedTileId)
            assertNull(fullscreenTileId)
        }
    }

    @Test
    fun attachingSavesTheGridTheBindingAndDropsADuplicate() {
        val grid = TerminalGrid(90, 25)
        twoTileCollection().withGridIntent("a", grid).run {
            assertEquals(grid, tiles.first().grid)
            assertEquals(twoTileCollection().tiles.last(), tiles.last())
        }
        val named =
            twoTileCollection().withLabel("a", "x").let { saved ->
                saved.copy(tiles = saved.tiles.map { it.copy(windowName = "vim") })
            }
        // A new pane in the same window keeps the window's name; a new window drops it.
        named.withBinding("a", TerminalBinding(2u, 70u)).tiles.first().run {
            assertEquals(70uL, paneId)
            assertEquals("vim", windowName)
        }
        named.withBinding("a", TerminalBinding(4u, 71u)).run {
            assertEquals(4uL, tiles.first().windowId)
            assertNull(tiles.first().windowName)
            assertEquals(named.tiles.last(), tiles.last())
        }
        twoTileCollection().withFullscreen("a").withDuplicateDropped("a", "b").run {
            assertEquals(listOf("b"), tiles.map { it.id })
            assertEquals(placed.tiles.single { it.id == "b" }.bounds, tiles.single().bounds)
            assertEquals("b", focusedTileId)
            assertNull(fullscreenTileId)
        }
    }
}
