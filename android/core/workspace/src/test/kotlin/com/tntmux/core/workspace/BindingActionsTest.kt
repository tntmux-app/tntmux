package com.tntmux.core.workspace

import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.ExtraKeyCatalog
import com.tntmux.core.input.ExtraKeyGroup
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.testing.FakeTerminalEngine
import com.tntmux.core.testing.navigationCollection
import com.tntmux.core.testing.snapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What keys can be bound to: the actions, and where each goes next. */
@OptIn(ExperimentalCoroutinesApi::class)
class BindingActionsTest {
    @Test
    fun actionsAreExtraKeysWithStableUniqueIdsInTheirOwnGroup() {
        val ids = ExtraKeyCatalog.all.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(
            BindingAction.entries.all {
                ExtraKeyCatalog.isValidId(it.id) && it.group == ExtraKeyGroup.ACTIONS
            },
        )
        assertEquals(
            listOf(
                "next_window",
                "prev_window",
                "split_beside",
                "split_below",
                "zoom_pane",
                "new_window",
                "next_tile",
                "prev_tile",
                "fullscreen",
                "keyboard",
                "palette",
                "paste",
                "clear_focus",
            ),
            BindingAction.entries.map { it.id },
        )
        assertEquals(
            listOf(ExtraKey.ESCAPE, BindingAction.ZOOM_PANE),
            ExtraKeyCatalog.resolve(listOf("esc", "zoom_pane", "newer_action"), emptyList()),
        )
        assertEquals(
            setOf(BindingAction.NEXT_WINDOW, BindingAction.NEXT_TILE),
            FORWARD_ACTIONS,
        )
        assertTrue(BindingAction.entries.all { it.label.isNotBlank() })
    }

    @Test
    fun aSplitFocusesTheFirstNewVisiblePaneOfItsWindow() {
        val pane = snapshot().windows.single().panes.single()
        val engine = FakeTerminalEngine()
        val frame =
            TerminalWindowFrame(
                2u,
                TerminalGrid(80, 24),
                listOf(7uL, 12uL, 9uL, 11uL, 13uL).map {
                    TerminalPane(pane.copy(id = it, visible = it != 9uL), engine)
                },
            )
        assertEquals(11uL, splitPaneFocus(frame, 2u, setOf(7u)))
        assertEquals(12uL, splitPaneFocus(frame, 2u, setOf(7u, 11u)))
        assertNull("only a hidden pane is new", splitPaneFocus(frame, 2u, setOf(7u, 11u, 12u, 13u)))
        assertNull("another window shows", splitPaneFocus(frame, 3u, setOf(7u)))
        assertNull("no window shows", splitPaneFocus(null, 2u, setOf(7u)))
    }

    @Test
    fun windowsGoOnAroundTheEnds() {
        val windows = listOf(1uL, 4uL, 9uL)
        assertEquals(4uL, nextWindow(windows, 1u, 1))
        assertEquals(1uL, nextWindow(windows, 9u, 1))
        assertEquals(9uL, nextWindow(windows, 1u, -1))
        assertEquals(1uL, nextWindow(windows, 4u, -1))
        assertNull("not one of them", nextWindow(windows, 5u, 1))
        assertNull("no window", nextWindow(windows, null, 1))
        assertNull("nowhere else to go", nextWindow(listOf(1uL), 1u, 1))
        assertNull(nextWindow(emptyList(), 1u, 1))
    }

    @Test
    fun tilesGoOnInFullscreensOrderAroundTheEndsOfTheDesktop() {
        val saved =
            navigationCollection().let { s ->
                val a = s.tiles.first()
                s.copy(
                    tiles =
                        listOf(
                            a.copy(
                                id = "left",
                                windowId = 1u,
                                bounds = TileRect(0f, 50f, 200f, 150f),
                            ),
                            a.copy(
                                id = "low",
                                windowId = 2u,
                                bounds = TileRect(300f, 300f, 200f, 150f),
                            ),
                            a.copy(
                                id = "top",
                                windowId = 3u,
                                bounds = TileRect(300f, 0f, 200f, 150f),
                            ),
                        ),
                    focusedTileId = "left",
                )
            }
        assertEquals("top", saved.nextTile(1))
        assertEquals("low", saved.copy(focusedTileId = "top").nextTile(1))
        assertEquals("left", saved.copy(focusedTileId = "low").nextTile(1))
        assertEquals("low", saved.nextTile(-1))
        assertNull("no focus", saved.copy(focusedTileId = null).nextTile(1))
        assertNull("no other tile", saved.copy(tiles = saved.tiles.take(1)).nextTile(1))
    }
}
