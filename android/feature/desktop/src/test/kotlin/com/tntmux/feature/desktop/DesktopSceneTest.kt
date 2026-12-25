package com.tntmux.feature.desktop

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.FakeTerminalEngine
import com.tntmux.core.testing.host
import com.tntmux.core.testing.snapshot
import com.tntmux.core.workspace.AutoRetry
import com.tntmux.core.workspace.TerminalPane
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.TerminalWindowFrame
import com.tntmux.ffi.HostKeyFirstContact
import kotlin.math.floor
import org.connectbot.terminal.SelectionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The desktop's scene (docs/rendering.md, "The GL desktop"): which tiles show, where their panes
 * lie, and which terminal takes touches.
 */
class DesktopSceneTest {
    private fun tile(id: String, bounds: TileRect, window: ULong) =
        SavedTile(
            id,
            host().id,
            host().connectionFingerprint(),
            42u,
            SessionTargetIdentity(1u, 2u, 3u),
            windowId = window,
            grid = TerminalGrid(80, 24),
            bounds = bounds,
        )

    // Under a camera at half zoom on an 800×600 desktop at density 2, tile a lies partly off the
    // desktop's top left, b lies over it with its content at (90, 112, 400, 268), and c lies far
    // off the desktop.
    private val saved =
        SavedCollection(
            tiles =
                listOf(
                    tile("a", TileRect(0f, 0f, 400f, 300f), 1u),
                    tile("b", TileRect(100f, 100f, 400f, 300f), 2u),
                    tile("c", TileRect(5000f, 5000f, 200f, 200f), 3u),
                ),
            focusedTileId = "b",
            viewport = DesktopViewport(10f, 20f, 0.5f),
        )

    private val pane = snapshot().windows.single().panes.single()

    // Tile b's window: panes 7 and 8 side by side in an 80×24 grid.
    private val split =
        TerminalWindowFrame(
            2u,
            TerminalGrid(80, 24),
            listOf(
                TerminalPane(
                    pane.copy(id = 7u, x = 0u, y = 0u, width = 40u, height = 24u),
                    engine(),
                ),
                TerminalPane(
                    pane.copy(id = 8u, x = 41u, y = 0u, width = 39u, height = 24u),
                    engine(),
                ),
            ),
        )

    private fun engine() = FakeTerminalEngine()

    private val live = TerminalUiState.Live("main", 7u, paused = false)

    // Cells half as wide as their text is high.
    private val measure = { size: Float -> size / 2 to size }

    private fun scene(
        saved: SavedCollection = this.saved,
        b: TileInput = TileInput(live, frame = split),
        others: Map<String, TileInput> = emptyMap(),
        exiting: Boolean = false,
        covering: Boolean = false,
        keyboardRequested: Boolean = false,
        fullscreenScales: Map<String, Float> = emptyMap(),
        resizes: Map<String, SavedTile> = emptyMap(),
        pans: Map<String, GridPan> = emptyMap(),
        snap: (Float) -> Float = { it },
        moving: Boolean = false,
        now: Long = 0,
        actionError: String? = null,
        workspaceError: String? = null,
        notificationsGranted: Boolean = true,
        idle: Boolean = false,
        listening: Boolean = false,
        exploring: Boolean = false,
        linesForAll: Boolean = false,
    ) =
        desktopScene(
            PixelRect(0, 0, 800, 600),
            desktopLayout(saved, 800, 600, density = 2f),
            mapOf("b" to b) + others,
            exiting = exiting,
            covering = covering,
            keyboardRequested = keyboardRequested,
            density = 2f,
            editRow = 48,
            fullscreenScales = fullscreenScales,
            resizes = resizes,
            pans = pans,
            measure = measure,
            snap = snap,
            moving = moving,
            now = now,
            actionError = actionError,
            workspaceError = workspaceError,
            notificationsGranted = notificationsGranted,
            idle = idle,
            listening = listening,
            exploring = exploring,
            linesForAll = linesForAll,
        )

    private fun DesktopPanes.places() = panes.map {
        it.pane.snapshot.id to PixelRect(it.left, it.top, it.width, it.height)
    }

    @Test
    fun tilesShowWhileExposedOrWhileTheyKeepTheKeyboardTheyAskedFor() {
        val shown = scene()
        assertEquals(PixelRect(0, 0, 800, 600), shown.desktop)
        assertEquals(listOf("a", "b", "c"), shown.layout!!.tiles.map { it.tile.id })
        assertEquals(
            "a tile off the desktop doesn't show",
            listOf("a", "b"),
            shown.tiles.keys.toList(),
        )
        val offFocused = saved.copy(focusedTileId = "c")
        assertEquals(listOf("a", "b"), scene(offFocused).tiles.keys.toList())
        assertEquals(
            "the focused tile keeps the keyboard it asked for off the desktop",
            listOf("a", "b", "c"),
            scene(offFocused, keyboardRequested = true).tiles.keys.toList(),
        )
        assertEquals(
            "but not while the workspace exits",
            listOf("a", "b"),
            scene(offFocused, keyboardRequested = true, exiting = true).tiles.keys.toList(),
        )
        assertEquals(
            "or while a panel covers the desktop",
            listOf("a", "b"),
            scene(offFocused, keyboardRequested = true, covering = true).tiles.keys.toList(),
        )
    }

    @Test
    fun aLiveTilesPanesLieInItsContentWithTheMetricsThatAResizeStartsFrom() {
        val b = scene().tiles.getValue("b")
        assertTrue(b.live)
        assertSame(split, b.frame)
        assertEquals("below the title bar", PixelRect(90, 112, 400, 268), b.content)
        val panes = b.panes!!
        assertEquals("the grid's fit", 10f, panes.fontPixels, 0.01f)
        assertEquals(
            "each pane at its cells",
            listOf(7uL to PixelRect(90, 112, 200, 240), 8uL to PixelRect(295, 112, 195, 240)),
            panes.places(),
        )
        val metrics = b.metrics!!
        assertEquals(TerminalGrid(80, 24), metrics.grid)
        assertEquals(400 to 268, metrics.viewportWidth to metrics.viewportHeight)
        // Whole-pixel rows snap the drawn size, but a resize measures from the size before it.
        val snapped = scene(snap = { floor(it) }).tiles.getValue("b")
        assertEquals(9f, snapped.panes!!.fontPixels, 0f)
        assertEquals(snapped.panes!!.rendered, snapped.metrics!!.fontPixels, 0f)
        assertEquals(panes.rendered, snapped.metrics!!.fontPixels, 0f)
        assertEquals(
            "cells at the rendered size",
            snapped.metrics!!.fontPixels / 2 to snapped.metrics!!.fontPixels,
            snapped.metrics!!.cellWidth to snapped.metrics!!.cellHeight,
        )
        // A tile without a controller, a background one, or one with no frame yet has no panes.
        for (none in
            listOf(
                scene().tiles.getValue("a"),
                scene(b = TileInput(live, foreground = false, frame = split)).tiles.getValue("b"),
                scene(b = TileInput(live)).tiles.getValue("b"),
            )) {
            assertNull(none.frame)
            assertNull(none.panes)
            assertNull(none.metrics)
        }
        assertFalse(
            "in the background",
            scene(b = TileInput(live, foreground = false)).tiles.getValue("b").live,
        )
        val reconnecting =
            scene(
                    b =
                        TileInput(
                            TerminalUiState.Reconnecting(live, 0L, inFlight = true),
                            frame = split,
                        ),
                )
                .tiles
                .getValue("b")
        assertTrue("a reconnecting tile shows its stale terminal", reconnecting.live)
        assertEquals(panes.places(), reconnecting.panes!!.places())
    }

    @Test
    fun aResizeShowsItsOwnTextSizeAndTheGridPansOutsideAPaneEdit() {
        // At 20 dp, half zoom, and density 2, the grid's 20-pixel text overflows the content, so
        // it can pan.
        val resized = saved.tiles[1].copy(textSize = TileTextSize(20f, TerminalGrid(80, 24)))
        val pans = mapOf("b" to GridPan(3, 1))
        val b = scene(resizes = mapOf("b" to resized), pans = pans).tiles.getValue("b")
        assertEquals(0, b.row)
        assertFalse(b.editing)
        val panned = b.panes!!
        assertEquals(20f, panned.rendered, 0f)
        assertEquals(GridPan(3, 1), panned.pan)
        assertEquals(
            "less the pan",
            90 - 3 * 10 to 112 - 20,
            panned.panes[0].left to panned.panes[0].top,
        )
        // A pane edit's buttons take a row above the terminal, and hold the grid unpanned.
        val editing =
            scene(
                    b = TileInput(live, frame = split, editing = true),
                    resizes = mapOf("b" to resized),
                    pans = pans,
                )
                .tiles
                .getValue("b")
        assertTrue(editing.editing)
        assertEquals(48, editing.row)
        assertEquals(PixelRect(90, 160, 400, 220), editing.content)
        assertEquals(GridPan.NONE, editing.panes!!.pan)
        assertEquals(90 to 160, editing.panes!!.panes[0].left to editing.panes!!.panes[0].top)
        assertEquals(
            400 to 220,
            editing.metrics!!.viewportWidth to editing.metrics!!.viewportHeight,
        )
        assertFalse(
            "an edit needs a terminal to edit",
            scene(b = TileInput(live, editing = true)).tiles.getValue("b").editing,
        )
    }

    @Test
    fun aClippedGridShowsItsEdgesAndTheFocusedTilesMarksPanIt() {
        val fit = scene().tiles.getValue("b")
        assertNull("a grid that fits isn't clipped", fit.clip)
        assertEquals(GridPan.NONE, fit.pan)
        assertTrue(fit.marks.isEmpty())
        // At 20-pixel text, b's 800×480 grid overflows its 400×268 content.
        val resized =
            mapOf("b" to saved.tiles[1].copy(textSize = TileTextSize(20f, TerminalGrid(80, 24))))
        val pans = mapOf("b" to GridPan(3, 1))
        val b = scene(resizes = resized, pans = pans).tiles.getValue("b")
        val all = listOf(ClipEdge.LEFT, ClipEdge.TOP, ClipEdge.RIGHT, ClipEdge.BOTTOM)
        assertEquals(ClippedRegion(all, offscreen = false), b.clip)
        assertEquals("the pan it takes", GridPan(3, 1), b.pan)
        assertEquals(
            "a 48 dp square in the middle of each clipped edge",
            listOf(
                PixelRect(90, 198, 96, 96) to ClipEdge.LEFT,
                PixelRect(242, 112, 96, 96) to ClipEdge.TOP,
                PixelRect(394, 198, 96, 96) to ClipEdge.RIGHT,
                PixelRect(242, 284, 96, 96) to ClipEdge.BOTTOM,
            ),
            b.marks,
        )
        val far =
            scene(resizes = resized, pans = mapOf("b" to GridPan(100, 100))).tiles.getValue("b")
        assertEquals("clamped to the grid's last cells", GridPan(40, 11), far.pan)
        assertEquals(listOf(ClipEdge.LEFT, ClipEdge.TOP), far.clip!!.edges)
        // A tile that isn't focused pans, but has no marks.
        val unfocused =
            scene(saved.copy(focusedTileId = "a"), resizes = resized, pans = pans)
                .tiles
                .getValue("b")
        assertEquals(all, unfocused.clip!!.edges)
        assertEquals(GridPan(3, 1), unfocused.pan)
        assertTrue(unfocused.marks.isEmpty())
        // During a pane edit or a reconnect, the pan waits, and the marks take no finger.
        val editing =
            scene(
                    b = TileInput(live, frame = split, editing = true),
                    resizes = resized,
                    pans = pans,
                )
                .tiles
                .getValue("b")
        assertEquals(
            "the edit's unpanned grid",
            listOf(ClipEdge.RIGHT, ClipEdge.BOTTOM),
            editing.clip!!.edges,
        )
        assertNull(editing.pan)
        assertTrue(editing.marks.isEmpty())
        val reconnecting =
            scene(
                    b =
                        TileInput(
                            TerminalUiState.Reconnecting(live, 0L, inFlight = true),
                            frame = split,
                        ),
                    resizes = resized,
                    pans = pans,
                )
                .tiles
                .getValue("b")
        assertEquals(all, reconnecting.clip!!.edges)
        assertNull(reconnecting.pan)
        assertTrue(reconnecting.marks.isEmpty())
        assertNull("no grid, no clip", scene(b = TileInput(live)).tiles.getValue("b").clip)
    }

    @Test
    fun theDesktopsEdgesClipTheFocusedTileExceptInFullscreenOrWhileTheCameraMoves() {
        assertNull("b lies within the desktop", scene().focusedClip)
        val a = saved.copy(focusedTileId = "a")
        assertEquals(
            ClippedRegion(listOf(ClipEdge.LEFT, ClipEdge.TOP), offscreen = false),
            scene(a).focusedClip,
        )
        assertEquals(
            ClippedRegion(listOf(ClipEdge.RIGHT, ClipEdge.BOTTOM), offscreen = true),
            scene(saved.copy(focusedTileId = "c")).focusedClip,
        )
        assertNull(scene(a, moving = true).focusedClip)
        assertNull(scene(a.copy(fullscreenTileId = "a")).focusedClip)
    }

    @Test
    fun fullscreenFitsTheTilesOwnTextSizeAtItsScale() {
        val fullscreen = saved.copy(fullscreenTileId = "b")
        val b = scene(fullscreen).tiles.getValue("b")
        assertEquals(PixelRect(0, 64, 800, 536), b.content)
        val atOne = saved.tiles[1].fullscreenFontPixels(1f, 2f, measure)!!
        assertEquals(atOne, b.panes!!.rendered, 0f)
        val scaled = scene(fullscreen, fullscreenScales = mapOf("b" to 1.5f)).tiles.getValue("b")
        assertEquals(
            "its scale, even beyond the fit",
            atOne * 1.5f,
            scaled.panes!!.rendered,
            0.001f,
        )
    }

    @Test
    fun theFocusedLiveTilesTerminalTakesTouchesAndKeysWhileNothingHoldsThem() {
        val shown = scene()
        assertEquals("b", shown.inTile)
        assertTrue(shown.tiles.getValue("b").scrolls)
        assertTrue(shown.tiles.getValue("b").takesInput)
        assertFalse("tile a isn't focused", shown.tiles.getValue("a").scrolls)
        assertFalse(shown.tiles.getValue("a").takesInput)
        // Switching windows or refreshing, its touches only scroll its history.
        for (held in
            listOf(
                TileInput(live, frame = split, switching = true),
                TileInput(live, frame = split, interactive = false),
            )) {
            val b = scene(b = held)
            assertEquals("b", b.inTile)
            assertTrue(b.tiles.getValue("b").scrolls)
            assertFalse(b.tiles.getValue("b").takesInput)
        }
        // A reconnecting tile's cover takes touches, as does a pane edit's.
        val reconnecting =
            scene(
                b =
                    TileInput(
                        TerminalUiState.Reconnecting(live, 0L, inFlight = true),
                        frame = split,
                    ),
            )
        assertNull(reconnecting.inTile)
        assertTrue(reconnecting.tiles.getValue("b").scrolls)
        assertNull(scene(b = TileInput(live, frame = split, editing = true)).inTile)
        assertNull("no terminal yet", scene(b = TileInput(live)).inTile)
        // An exit or a covering panel holds the terminal entirely.
        for (held in listOf(scene(exiting = true), scene(covering = true))) {
            assertNull(held.inTile)
            assertFalse(held.tiles.getValue("b").scrolls)
            assertFalse(held.tiles.getValue("b").takesInput)
        }
    }

    @Test
    fun eachTileCarriesTheBodyAndNoticesOfItsInput() {
        val body = TileBody("Terminal unavailable", listOf("Host unreachable"))
        val notices = listOf(TileNotice("Refreshing…"))
        val shown = scene(b = TileInput(live, frame = split, body = body, notices = notices))
        assertSame(body, shown.tiles.getValue("b").body)
        assertEquals(notices, shown.tiles.getValue("b").notices)
        // Tile a's input has neither.
        assertNull(shown.tiles.getValue("a").body)
        assertEquals(emptyList<TileNotice>(), shown.tiles.getValue("a").notices)
    }

    @Test
    fun aSelectionShowsOnItsPaneWhileItsTileTakesInput() {
        fun selection(paneId: ULong) =
            SelectionInput(
                paneId,
                listOf(intArrayOf(0, 0, 3)),
                intArrayOf(0, 0),
                intArrayOf(0, 3),
                intArrayOf(0, 3),
                SelectionMode.CHARACTER,
                extending = false,
                dragging = false,
            )
        val selected = selection(8u)
        val b = scene(b = TileInput(live, frame = split, selection = selected)).tiles.getValue("b")
        // It lies in pane 8, as the tile's panes do, and shows there as selectionGeometry places
        // it.
        val panes = b.panes!!
        val place = panes.panes.single { it.pane.snapshot.id == 8uL }
        val pane =
            SelectionPane(
                place.left,
                place.top,
                panes.cellWidth,
                panes.cellHeight,
                24,
                39,
                place.width.toFloat(),
                place.height.toFloat(),
            )
        val placed =
            selectionGeometry("b", pane, selected, PixelRect(0, 0, 800, 600), 2f, b.tile.content)
        val shown = b.selection!!
        assertEquals(8uL, shown.paneId)
        assertEquals(pane, shown.pane)
        assertEquals(placed.highlights, shown.highlights)
        assertEquals(placed.handles, shown.handles)
        assertEquals(placed.handlePointsDown, shown.handlePointsDown)
        assertEquals(placed.bar, shown.bar)
        // None shows while the tile takes no input, during a pane edit, or for a pane its window
        // doesn't show.
        for (held in
            listOf(
                TileInput(live, frame = split, switching = true, selection = selected),
                TileInput(live, frame = split, editing = true, selection = selected),
                TileInput(live, frame = split, selection = selection(9u)),
            )) assertNull(scene(b = held).tiles.getValue("b").selection)
        // Nor on a tile that isn't focused.
        val a = TileInput(live, frame = split, selection = selected)
        assertNull(scene(others = mapOf("a" to a)).tiles.getValue("a").selection)
    }

    @Test
    fun theSceneSaysWhichAlertsShowAndWhenTheDesktopDrawsAgain() {
        // A bound action's error comes before the workspace's.
        assertEquals("refused", scene(actionError = "refused", workspaceError = "unwritable").error)
        assertEquals("unwritable", scene(workspaceError = "unwritable").error)
        assertNull(scene().error)
        // The banner shows while notifications are off and the workspace isn't idle.
        assertTrue(scene(notificationsGranted = false).notificationsOff)
        assertFalse(scene(notificationsGranted = false, idle = true).notificationsOff)
        assertFalse(scene().notificationsOff)
        // A switching window that shows turns its chip's spinner.
        assertTrue(scene(b = TileInput(live, frame = split, switching = true)).spinning)
        assertFalse(scene().spinning)
        // A retrying tile's body draws again when its countdown next shows another second: 2.5 s
        // before its attempt, it shows 3 s until 0.5 s from now.
        val retrying = TerminalUiState.Failed("Host unreachable", AutoRetry(3_500))
        val body = TileBody("Reconnecting", listOf("Host unreachable"))
        assertEquals(1_500L, scene(b = TileInput(retrying, body = body), now = 1_000).countdown)
        // Not while no body shows, nor once its attempt is due.
        assertNull(scene(b = TileInput(retrying), now = 1_000).countdown)
        assertNull(scene(b = TileInput(retrying, body = body), now = 3_500).countdown)
        // The earliest of the shown tiles' next seconds: a's attempt 1.2 s away shows 1 s in 0.2 s.
        val sooner = TerminalUiState.Failed("Host unreachable", AutoRetry(2_200))
        assertEquals(
            1_200L,
            scene(
                    b = TileInput(retrying, body = body),
                    others = mapOf("a" to TileInput(sooner, body = body)),
                    now = 1_000,
                )
                .countdown,
        )
        // Tile c, off the desktop, shows nothing, so it neither spins nor counts down.
        assertFalse(
            scene(others = mapOf("c" to TileInput(live, frame = split, switching = true))).spinning,
        )
        assertNull(
            scene(
                    b = TileInput(),
                    others = mapOf("c" to TileInput(retrying, body = body)),
                    now = 1_000,
                )
                .countdown,
        )
        // The tree reads terminal lines for a screen reader, or for every service with the
        // setting on, while one listens.
        assertTrue(scene(listening = true, exploring = true).readsLines)
        assertTrue(scene(listening = true, linesForAll = true).readsLines)
        assertFalse(scene(listening = true).readsLines)
        assertFalse(scene(exploring = true, linesForAll = true).readsLines)
        // On a new desktop area, the scene keeps all of it until the tiles are laid out again.
        val moved =
            scene(
                    b = TileInput(retrying, body = body, switching = true),
                    now = 1_000,
                    workspaceError = "unwritable",
                    notificationsGranted = false,
                    listening = true,
                    exploring = true,
                )
                .on(PixelRect(0, 0, 400, 300))
        assertEquals(PixelRect(0, 0, 400, 300), moved.desktop)
        assertEquals(listOf("a", "b"), moved.tiles.keys.toList())
        assertEquals("unwritable", moved.error)
        assertTrue(moved.notificationsOff)
        assertTrue(moved.spinning)
        assertEquals(1_500L, moved.countdown)
        assertTrue(moved.readsLines)
    }

    @Test
    fun theFirstExposedTileInTheForegroundAsksForItsTrustDecision() {
        val prompt =
            TerminalUiState.TrustPrompt(
                HostKeyFirstContact(
                    "host",
                    22u,
                    "ssh-ed25519",
                    "SHA256:first",
                    "ssh-ed25519 key",
                    emptyList(),
                ),
            )
        assertNull(scene().trust)
        assertEquals("b" to prompt, scene(b = TileInput(prompt)).trust)
        assertEquals(
            "the first tile in drawing order asks first",
            "a" to prompt,
            scene(b = TileInput(prompt), others = mapOf("a" to TileInput(prompt))).trust,
        )
        assertNull(
            "a terminal in the background waits",
            scene(b = TileInput(prompt, foreground = false)).trust,
        )
        val offFocused = saved.copy(focusedTileId = "c")
        val kept =
            scene(offFocused, others = mapOf("c" to TileInput(prompt)), keyboardRequested = true)
        assertTrue(kept.tiles.containsKey("c"))
        assertNull("a tile kept only for its keyboard, off the desktop, waits", kept.trust)
        assertEquals(
            "a scene on another area keeps its prompt",
            "b" to prompt,
            scene(b = TileInput(prompt)).on(PixelRect(0, 0, 400, 300)).trust,
        )
    }

    @Test
    fun dismissedDisconnectedOverlayAllowsLocalInspectPanSelectionAndCountdownWithoutRemoteInput() {
        val resized = saved.tiles[1].copy(textSize = TileTextSize(20f, TerminalGrid(80, 24)))
        val pans = mapOf("b" to GridPan(3, 1))
        val reconnecting =
            TerminalUiState.Reconnecting(
                live,
                1_000L,
                false,
                "lost",
                AutoRetry(nextAttemptAtMillis = 5_500L),
            )
        val selectionInput =
            SelectionInput(
                7u,
                listOf(intArrayOf(0, 0, 5)),
                intArrayOf(0, 0),
                intArrayOf(0, 5),
                intArrayOf(0, 5),
                org.connectbot.terminal.SelectionMode.CHARACTER,
                extending = false,
                dragging = false,
            )
        val dismissed =
            scene(
                b =
                    TileInput(
                        reconnecting,
                        frame = split,
                        selection = selectionInput,
                        overlayDismissed = true,
                    ),
                resizes = mapOf("b" to resized),
                pans = pans,
                now = 1_000L,
            )
        val b = dismissed.tiles.getValue("b")
        assertTrue(b.live)
        assertFalse("Disconnected tile never takes remote input", b.takesInput)
        assertTrue("Dismissed stale tile allows local inspection", b.allowsLocalInspect)
        assertEquals("b", dismissed.inTile)
        assertEquals(GridPan(3, 1), b.pan)
        assertTrue(b.marks.isNotEmpty())
        assertEquals(1_500L, dismissed.countdown)
        assertFalse(
            "Selection toolbar omits Paste on disconnected tiles",
            b.selection!!.bar!!.canPaste,
        )

        // Closed tile with retained stale buffers behaves the same when dismissed.
        val closedDismissed =
            scene(
                b =
                    TileInput(
                        TerminalUiState.Closed(
                            com.tntmux.ffi.CloseReason.REMOTE_EXIT,
                            com.tntmux.core.workspace.StaleTerminal(live, 2_000L),
                        ),
                        frame = split,
                        selection = selectionInput,
                        overlayDismissed = true,
                    ),
                resizes = mapOf("b" to resized),
                pans = pans,
            )
        val closedB = closedDismissed.tiles.getValue("b")
        assertTrue(closedB.live)
        assertFalse(closedB.takesInput)
        assertTrue(closedB.allowsLocalInspect)
        assertEquals("b", closedDismissed.inTile)
        assertFalse(closedB.selection!!.bar!!.canPaste)

        // A non-exposed tile retained only for keyboard input must not schedule countdown wakeups.
        val offFocused = saved.copy(focusedTileId = "c")
        val offscreenDismissed =
            scene(
                offFocused,
                others =
                    mapOf(
                        "c" to
                            TileInput(
                                reconnecting,
                                frame = split,
                                overlayDismissed = true,
                            ),
                    ),
                keyboardRequested = true,
                now = 1_000L,
            )
        assertTrue(offscreenDismissed.tiles.containsKey("c"))
        assertNull(
            "Off-screen dismissed stale tile must not schedule countdown ticks",
            offscreenDismissed.countdown,
        )
    }
}
