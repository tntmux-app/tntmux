package com.tntmux.feature.desktop

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.host
import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.grid
import com.tntmux.terminal.gl.TerminalReadRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The desktop's accessibility tree (docs/rendering.md, "UI-thread rules"): the desktop and its
 * actions, each shown tile with its chrome, and the focused tile's clipping.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class DesktopAccessibilityTest {
    private val strings by lazy { DesktopStrings(RuntimeEnvironment.getApplication().resources) }

    private val desktop = PixelRect(0, 0, 800, 600)

    private fun tile(id: String, rect: PixelRect, focused: Boolean = false) =
        DesktopTileLayout(
            SavedTile(
                id,
                host().id,
                host().connectionFingerprint(),
                42u,
                SessionTargetIdentity(1u, 2u, 3u),
                windowId = 2u,
                grid = TerminalGrid(80, 24),
                bounds = TileRect(0f, 0f, 300f, 400f),
            ),
            0,
            rect,
            32,
            1f,
            focused = focused,
            exposed = true,
            partial = false,
        )

    private fun facts(
        id: String,
        rect: PixelRect,
        focused: Boolean = false,
        host: String = "laptop",
        editable: Boolean = true,
        fullscreen: Boolean = false,
        steps: Pair<Boolean, Boolean>? = null,
        grip: Boolean = true,
        terminal: DesktopTerminalFacts? = null,
        overlay: Boolean = false,
        texts: List<DesktopChromeText> = emptyList(),
    ) =
        DesktopTileFacts(
            tile(id, rect, focused),
            "shell",
            host,
            PixelRect(rect.left + 2, rect.top + 2, 80, 28),
            PixelRect(rect.left + rect.width - 48, rect.top, 48, 32),
            PixelRect(rect.left + rect.width - 48, rect.top + rect.height - 48, 48, 48).takeIf {
                grip
            },
            editable,
            fullscreen,
            steps,
            notice =
                ("Matched 80×24" to PixelRect(rect.left, rect.top + 100, 60, 16)).takeIf {
                    focused
                },
            rate =
                ("10 fps" to PixelRect(rect.left + rect.width - 40, rect.top + 32, 40, 16)).takeIf {
                    focused
                },
            terminal,
            overlay,
            texts,
        )

    private fun tileScene(tile: DesktopTileLayout, body: TileBody) =
        TileScene(
            tile,
            live = false,
            scrolls = false,
            takesInput = false,
            editing = false,
            row = 0,
            content = tile.content,
            frame = null,
            panes = null,
            metrics = null,
            clip = null,
            pan = null,
            marks = emptyList(),
            body = body,
            notices = emptyList(),
            selection = null,
        )

    @Test
    fun theTreeShowsTheScenesTilesWithTheirChromeWhereTheFrameDrewIt() {
        // At density 2: a, focused, on the left, and b on the right, whose body is the reconnect
        // status over its terminal. Tile c lies off the desktop.
        val a = tile("a", PixelRect(0, 0, 400, 300), focused = true)
        val b = tile("b", PixelRect(400, 0, 400, 300))
        val c = tile("c", PixelRect(900, 0, 100, 100)).copy(exposed = false)
        val camera = DesktopViewport(0f, 0f, 1f)
        val layout =
            DesktopLayout(
                viewportSaved = true,
                camera = camera,
                fullscreen = null,
                tiles = listOf(a, b, c),
                width = 800,
                height = 600,
                area = desktop,
            )
        val scene =
            DesktopScene(
                desktop,
                layout,
                mapOf("b" to tileScene(b, TileBody("Reconnecting", emptyList(), overlay = true))),
                focusedClip = ClippedRegion(listOf(ClipEdge.LEFT), offscreen = false),
            )
        val painted =
            PaintedChrome(
                tiles =
                    mapOf(
                        "a" to
                            TileChrome(
                                PixelRect(2, 2, 80, 28),
                                emptyList(),
                                emptyList(),
                                listOf(DesktopChromeText(PixelRect(0, 40, 200, 20), "Paused")),
                                "Matched 80×24" to PixelRect(0, 100, 60, 16),
                                "10 fps" to PixelRect(360, 32, 40, 16),
                            ),
                    ),
                message = "Empty desktop" to PixelRect(200, 280, 400, 40),
                error = "Unwritable" to PixelRect(0, 560, 800, 40),
            )
        val names =
            listOf("a" to "shell", "b" to "logs", "c" to "top").associate { (id, label) ->
                id to TileNames(label, "main", "laptop", "laptop")
            }
        fun tree(
            scene: DesktopScene = DesktopScene(desktop),
            exiting: Boolean = false,
            steps: Pair<Boolean, Boolean>? = null,
        ) =
            strings.desktopTree(
                scene,
                painted,
                names,
                exiting,
                steps,
                terminals =
                    mapOf(
                        "a" to
                            {
                                DesktopTerminalFacts(
                                    "Live terminal",
                                    a.content,
                                    null,
                                    emptyList(),
                                    null,
                                )
                            },
                    ),
                programs = mapOf("a" to "vim"),
                density = 2f,
                keyboard = false,
                covered = false,
            )
        fun List<DesktopNode>.node(key: String) = single { it.key == key }
        assertTrue("no workspace, no tree", tree().isEmpty())
        val nodes = tree(scene)
        // The exposed tiles show, with a's chrome where it was drawn and its program on its chip.
        assertTrue(nodes.none { it.key == "tile:c" })
        nodes.node("chip:a").let {
            assertEquals(PixelRect(2, 2, 80, 28), it.bounds)
            assertEquals("vim  shell  laptop", it.text)
        }
        assertTrue("b's chip wasn't drawn", nodes.none { it.key == "chip:b" })
        assertEquals("Matched 80×24", nodes.node("notice:a").text)
        assertEquals(PixelRect(360, 32, 40, 16), nodes.node("rate:a").bounds)
        // Its terminal is as the view reads it, with the texts the frame drew over it.
        assertEquals(a.content, nodes.node("terminal:a").bounds)
        nodes
            .single { it.text == "Paused" }
            .let {
                assertEquals("terminal:a", it.parent)
                assertEquals(PixelRect(0, 40, 200, 20), it.bounds)
            }
        // 48 dp buttons at the title bars' ends, and the focused tile's 48 dp grip in its corner.
        assertEquals(PixelRect(304, 0, 96, 32), nodes.node("fullscreen:a").bounds)
        assertEquals(PixelRect(704, 0, 96, 32), nodes.node("fullscreen:b").bounds)
        assertEquals(PixelRect(304, 204, 96, 96), nodes.node("grip:a").bounds)
        assertTrue(nodes.none { it.key == "grip:b" })
        // Tile b's body is the reconnect status over its terminal, and b can be focused.
        assertEquals(b.content, nodes.node("status:b").bounds)
        assertEquals(listOf("Focus tile"), nodes.node("tile:b").actions.map { it.first })
        // The focused tile's clipping, and the hint and the error where the frame drew them.
        assertTrue(nodes.node("clip").description!!.contains("shell"))
        assertEquals(PixelRect(200, 280, 400, 40), nodes.node("hint").bounds)
        assertEquals(PixelRect(0, 560, 800, 40), nodes.node("error").bounds)
        // During an exit, no tile is editable.
        tree(scene, exiting = true).let {
            assertTrue(it.node("tile:b").actions.isEmpty())
            assertFalse(it.node("fullscreen:a").enabled)
        }
        // In fullscreen on b, only b is editable, with its steps, and no tile has a grip.
        val full = DesktopScene(desktop, layout.copy(fullscreen = "b"))
        tree(full, steps = true to false).let {
            assertEquals(listOf("Previous tile"), it.node("title:b").actions.map { a -> a.first })
            assertTrue(it.node("title:a").actions.isEmpty())
            assertFalse(it.node("fullscreen:a").enabled)
            assertTrue(it.node("fullscreen:b").enabled)
            assertTrue(it.none { n -> n.key.startsWith("grip:") })
        }
        assertTrue(
            tree(full, exiting = true, steps = true to false).node("title:b").actions.isEmpty(),
        )
    }

    @Test
    fun theDesktopHasItsActionsAndEachTileItsChrome() {
        val nodes =
            strings.desktopNodes(
                desktop,
                listOf(
                    facts("a", PixelRect(0, 0, 300, 400), focused = true),
                    facts("b", PixelRect(400, 0, 300, 400), host = "", editable = false),
                ),
                null,
                keyboard = true,
                covered = false,
            )
        fun node(key: String) = nodes.single { it.key == key }
        node(DESKTOP_NODE).let {
            assertEquals("Virtual desktop", it.description)
            assertEquals(
                listOf("Open workspace menu", "Show keyboard"),
                it.actions.map { a -> a.first },
            )
            assertEquals(DesktopNodeAction.ShowKeyboard, it.actions[1].second)
        }
        node("tile:a").let {
            assertEquals("shell, laptop", it.description)
            assertTrue(it.selected)
            assertEquals(DESKTOP_NODE, it.parent)
            assertTrue("focused already", it.actions.isEmpty())
        }
        node("tile:b").let {
            assertEquals("shell", it.description)
            assertFalse(it.selected)
            assertTrue("not editable", it.actions.isEmpty())
        }
        // Another editable tile can be focused, as a tap does: only the focused tile has a grip.
        assertEquals(
            listOf("Focus tile" to DesktopNodeAction.Focus("c")),
            strings
                .desktopNodes(
                    desktop,
                    listOf(facts("c", PixelRect(0, 0, 300, 400))),
                    null,
                    keyboard = false,
                    covered = false,
                )
                .single { it.key == "tile:c" }
                .actions,
        )
        node("title:a").let {
            assertEquals("Move shell", it.description)
            assertTrue(it.actions.isEmpty())
            assertEquals(32, it.bounds.height)
        }
        node("chip:a").let {
            assertEquals("Tile menu for shell", it.description)
            assertEquals("shell  laptop", it.text)
            assertEquals(DesktopNodeAction.Menu("a"), it.click)
            assertEquals("title:a", it.parent)
        }
        assertEquals("shell", node("chip:b").text)
        node("chip:b").let {
            assertNull("not editable", it.click)
            assertFalse(it.enabled)
            assertTrue(it.button)
        }
        assertTrue(node("chip:a").enabled)
        node("fullscreen:a").let {
            assertEquals("Fullscreen shell", it.description)
            assertEquals(DesktopNodeAction.Fullscreen("a"), it.click)
        }
        assertNull(node("fullscreen:b").click)
        node("grip:a").let {
            assertEquals("Resize shell", it.description)
            assertEquals(
                listOf("Match other tmux client size" to DesktopNodeAction.Match("a")),
                it.actions,
            )
        }
        node("notice:a").let {
            assertEquals("Matched 80×24", it.text)
            assertTrue(it.live)
        }
        assertEquals("Frame rate of shell: 10 fps", node("rate:a").description)
        assertTrue(nodes.none { it.key == "notice:b" || it.key == "rate:b" || it.key == "clip" })
        // Without the keyboard to pull, only the menu.
        assertEquals(
            listOf("Open workspace menu"),
            strings
                .desktopNodes(desktop, emptyList(), null, keyboard = false, covered = false)
                .single()
                .actions
                .map { it.first },
        )
        // A panel or the drawer over it: nothing.
        assertTrue(
            strings
                .desktopNodes(
                    desktop,
                    listOf(facts("a", PixelRect(0, 0, 300, 400))),
                    null,
                    keyboard = true,
                    covered = true,
                )
                .isEmpty(),
        )
    }

    @Test
    fun eachTerminalHasItsStatePanesAndEditAndWhatItsBodySaysIsUnderIt() {
        val r = PixelRect(0, 0, 300, 400)
        val area = PixelRect(0, 32, 300, 368)
        val clip = ClippedRegion(listOf(ClipEdge.RIGHT), offscreen = false)
        val panes =
            listOf(
                DesktopPaneFacts(1u, "shell", PixelRect(0, 32, 150, 368), focused = true),
                DesktopPaneFacts(2u, "vim", PixelRect(150, 32, 150, 368), focused = false),
            )
        val texts =
            listOf(
                DesktopChromeText(
                    PixelRect(160, 32, 80, 40),
                    "History · 3 lines back",
                    pane = 2u,
                    source = "history:2",
                ),
                DesktopChromeText(
                    PixelRect(240, 32, 50, 40),
                    "Live",
                    TileControl(TileAction.LIVE, 2u),
                ),
                DesktopChromeText(
                    PixelRect(0, 32, 100, 20),
                    "Sizing failed: busy",
                    source = "notice",
                ),
                DesktopChromeText(
                    PixelRect(100, 32, 60, 40),
                    "Retry sizing",
                    TileControl(TileAction.RETRY_SIZING),
                    enabled = false,
                ),
                DesktopChromeText(
                    PixelRect(0, 380, 100, 20),
                    "Window switch failed",
                    source = SWITCH_TEXT,
                ),
            )
        val nodes =
            strings.desktopNodes(
                desktop,
                listOf(
                    facts(
                        "a",
                        r,
                        terminal =
                            DesktopTerminalFacts(
                                "Live terminal",
                                area,
                                clip,
                                panes,
                                "Pane divider handles",
                            ),
                        texts = texts,
                    ),
                ),
                null,
                keyboard = false,
                covered = false,
            )
        fun node(key: String) = nodes.single { it.key == key }
        node("terminal:a").let {
            assertEquals("Live terminal", it.description)
            assertEquals("tile:a", it.parent)
            assertEquals(area, it.bounds)
        }
        node("grid:a").let {
            assertEquals("Terminal grid", it.description)
            assertEquals(
                "Partly clipped: right. Enlarge tile or choose Bigger text to reduce cells.",
                it.state,
            )
        }
        node("pane:a:1").let {
            assertEquals("shell", it.description)
            assertTrue(it.selected)
            assertEquals("terminal:a", it.parent)
        }
        assertFalse(node("pane:a:2").selected)
        assertEquals("Pane divider handles", node("edit:a").description)
        // A pane's history and its Live ("Live vim") are the pane's; the notices the terminal's; a
        // button that isn't enabled acts not.
        node("text:a:history:2:1").let {
            assertEquals("History · 3 lines back", it.text)
            assertEquals("pane:a:2", it.parent)
        }
        node("button:a:LIVE:2").let {
            assertEquals("Live vim", it.description)
            assertEquals("Live", it.text)
            assertEquals("pane:a:2", it.parent)
            assertEquals(DesktopNodeAction.Control("a", TileControl(TileAction.LIVE, 2u)), it.click)
        }
        node("text:a:notice:Sizing failed: busy:1").let {
            assertEquals("Sizing failed: busy", it.text)
            assertEquals("terminal:a", it.parent)
        }
        node("button:a:RETRY_SIZING:null").let {
            assertNull(it.description)
            assertNull(it.click)
            assertFalse(it.enabled)
            assertTrue(it.button)
        }
        // The window switch's error belongs to the tile.
        assertEquals("tile:a", node("text:a:switch:Window switch failed:1").parent)
        assertEquals("button:a:LIVE:2", nodes.at(250f, 40f)?.key)
        // Keys follow what each text is, not its place among them: a history showing first renames
        // none of the others,
        // and a repeated text is named by which repeat it is.
        assertEquals(
            listOf("text:a:notice:Busy:1", "text:a:notice:Busy:2"),
            strings
                .desktopNodes(
                    desktop,
                    listOf(
                        facts(
                            "a",
                            r,
                            texts = List(2) { DesktopChromeText(area, "Busy", source = "notice") },
                        ),
                    ),
                    null,
                    keyboard = false,
                    covered = false,
                )
                .map { it.key }
                .filter { it.startsWith("text:") },
        )
        // A retry's countdown keeps one name as it counts, so TalkBack's place on it survives each
        // second.
        fun countdown(text: String) =
            strings
                .desktopNodes(
                    desktop,
                    listOf(
                        facts(
                            "a",
                            r,
                            texts = listOf(DesktopChromeText(area, text, source = RETRY_TEXT)),
                        ),
                    ),
                    null,
                    keyboard = false,
                    covered = false,
                )
                .single { it.key.startsWith("text:") }
        assertEquals(countdown("Next attempt in 3 s.").key, countdown("Next attempt in 2 s.").key)
        assertEquals("Next attempt in 2 s.", countdown("Next attempt in 2 s.").text)
        val fewer =
            strings.desktopNodes(
                desktop,
                listOf(
                    facts(
                        "a",
                        r,
                        terminal =
                            DesktopTerminalFacts(
                                "Live terminal",
                                area,
                                clip,
                                panes,
                                "Pane divider handles",
                            ),
                        texts = texts.drop(2),
                    ),
                ),
                null,
                keyboard = false,
                covered = false,
            )
        assertEquals(
            nodes
                .map { it.key }
                .filter { it.startsWith("text:a:notice") || it.startsWith("button:a:RETRY") },
            fewer
                .map { it.key }
                .filter { it.startsWith("text:") || it.startsWith("button:") }
                .filter { "switch" !in it },
        )
        // A pane that doesn't show leaves its history to the terminal.
        val hidden =
            strings.desktopNodes(
                desktop,
                listOf(
                    facts(
                        "a",
                        r,
                        terminal =
                            DesktopTerminalFacts(
                                "Live terminal",
                                area,
                                clip,
                                panes.map {
                                    if (it.id == 2uL) it.copy(bounds = PixelRect(900, 32, 10, 10))
                                    else it
                                },
                                null,
                            ),
                        texts = texts,
                    ),
                ),
                null,
                keyboard = false,
                covered = false,
            )
        assertEquals("terminal:a", hidden.single { it.key == "button:a:LIVE:2" }.parent)
        // A pane edit's overlay lies over the panes.
        assertEquals("edit:a", nodes.at(50f, 200f)?.key)
        // A stale terminal's reconnect status holds what its body says; with no terminal, the tile
        // does.
        val stale =
            strings.desktopNodes(
                desktop,
                listOf(
                    facts(
                        "a",
                        r,
                        terminal =
                            DesktopTerminalFacts(
                                "Stale terminal snapshot",
                                area,
                                null,
                                panes,
                                null,
                            ),
                        overlay = true,
                        texts = listOf(DesktopChromeText(area, "Reconnecting terminal")),
                    ),
                ),
                null,
                keyboard = false,
                covered = false,
            )
        stale
            .single { it.key == "status:a" }
            .let {
                assertEquals("Reconnect status", it.description)
                assertEquals("tile:a", it.parent)
            }
        assertEquals(
            "status:a",
            stale.single { it.key == "text:a::Reconnecting terminal:1" }.parent,
        )
        assertTrue(stale.none { it.key == "grid:a" || it.key == "edit:a" })
        val offline =
            strings.desktopNodes(
                desktop,
                listOf(
                    facts(
                        "a",
                        r,
                        texts =
                            listOf(
                                DesktopChromeText(area, "Disconnected"),
                                DesktopChromeText(area, "Resume", TileControl(TileAction.RESUME)),
                            ),
                    ),
                ),
                null,
                keyboard = false,
                covered = false,
            )
        assertEquals(
            listOf("tile:a", "tile:a"),
            offline
                .filter { it.key.startsWith("text:") || it.key.startsWith("button:") }
                .map { it.parent },
        )
        assertTrue(offline.none { it.key.startsWith("terminal:") })
    }

    @Test
    fun aPanesLinesReadAloudWithTheirActionsAndTheFocusedPanesLastLinesAreALiveRegion() {
        val area = PixelRect(0, 32, 300, 368)
        // Rows 20 px tall from y = 22: the first is cut by the area's top, the third lies below it.
        val rows =
            listOf(
                TerminalReadRow("$ ls", output = false, stamp = 10),
                TerminalReadRow(
                    "one",
                    output = true,
                    stamp = 11,
                    links = listOf("https://example.com/one"),
                ),
                TerminalReadRow("gone", output = false, stamp = 12),
            )
        val term =
            strings.desktopTerminalFacts(
                TerminalUiState.Live("main", 1u, paused = false),
                true,
                area,
                null,
                listOf(
                    DesktopPaneShown(1u, PixelRect(0, 22, 300, 40), 20f, rows, live = "one\n$ "),
                ),
                mapOf(1uL to "shell"),
                PaneEditMode.NONE,
            )
        val nodes =
            strings.desktopNodes(
                desktop,
                listOf(facts("a", PixelRect(0, 0, 300, 400), terminal = term)),
                null,
                keyboard = false,
                covered = false,
            )
        fun node(key: String) = nodes.single { it.key == key }
        node("line:a:1:0:10").let {
            assertEquals("$ ls", it.text)
            assertEquals("pane:a:1", it.parent)
            assertEquals(PixelRect(0, 32, 300, 10), it.bounds)
            assertEquals(
                listOf(
                    "Copy Line",
                    "Read Last Output",
                    "Jump to Next Prompt",
                    "Jump to Previous Prompt",
                ),
                it.actions.map { a -> a.first },
            )
            assertEquals(
                DesktopNodeAction.Line("a", 1u, 0, 10, LineAction.COPY),
                it.actions.first().second,
            )
        }
        // A line with a link (OSC 8) can open it; the others can't.
        assertEquals(
            listOf("Jump to Next Output", "Open Link"),
            node("line:a:1:1:11").actions.takeLast(2).map { it.first },
        )
        assertEquals(
            DesktopNodeAction.Line("a", 1u, 1, 11, LineAction.OPEN_LINK),
            node("line:a:1:1:11").actions.last().second,
        )
        assertEquals(PixelRect(0, 42, 300, 20), node("line:a:1:1:11").bounds)
        assertTrue(nodes.none { it.key.startsWith("line:a:1:2:") })
        node("output:a:1").let {
            assertEquals("one\n$ ", it.text)
            assertTrue(it.live)
            assertEquals("pane:a:1", it.parent)
        }
        // The live region is behind the lines: a touch on a line finds the line.
        assertEquals("line:a:1:1:11", nodes.at(10f, 50f)?.key)
        // No live region before anything settles, nor for a blank one.
        assertTrue(
            strings
                .desktopNodes(
                    desktop,
                    listOf(
                        facts(
                            "a",
                            PixelRect(0, 0, 300, 400),
                            terminal =
                                term.copy(
                                    panes =
                                        term.panes.map {
                                            it.copy(shown = it.shown.copy(live = " "))
                                        },
                                ),
                        ),
                    ),
                    null,
                    keyboard = false,
                    covered = false,
                )
                .none { it.key.startsWith("output:") },
        )
    }

    @Test
    fun aTerminalsFactsFollowItsStateAndPaneEdit() {
        val area = PixelRect(0, 32, 300, 368)
        val panes =
            listOf(
                DesktopPaneShown(1u, PixelRect(0, 32, 150, 368)),
                DesktopPaneShown(2u, PixelRect(150, 32, 200, 368)),
                DesktopPaneShown(3u, PixelRect(400, 32, 10, 10)),
            )
        val labels = mapOf(1uL to "shell", 2uL to "vim")
        val live = TerminalUiState.Live("main", 2u, paused = false)
        strings.desktopTerminalFacts(live, true, area, null, panes, labels, PaneEditMode.NONE).let {
            assertEquals("Live terminal", it.description)
            // The pane past the area doesn't show; one cut by it is cut; an untitled one is a Pane.
            assertEquals(
                listOf(
                    "shell" to PixelRect(0, 32, 150, 368),
                    "vim" to PixelRect(150, 32, 150, 368),
                ),
                it.panes.map { p -> p.label to p.bounds },
            )
            assertEquals(listOf(false, true), it.panes.map { p -> p.focused })
            assertNull(it.edit)
        }
        assertEquals(
            "Pane",
            strings
                .desktopTerminalFacts(
                    live,
                    true,
                    area,
                    null,
                    listOf(DesktopPaneShown(4u, area)),
                    labels,
                    PaneEditMode.NONE,
                )
                .panes
                .single()
                .label,
        )
        strings
            .desktopTerminalFacts(live, false, area, null, panes, labels, PaneEditMode.RESIZE)
            .let {
                assertEquals("Refreshing terminal", it.description)
                assertEquals("Pane divider handles", it.edit)
            }
        val stale = TerminalUiState.Reconnecting(live.copy(paneId = 1u), 0L, inFlight = true)
        strings
            .desktopTerminalFacts(stale, true, area, null, panes, labels, PaneEditMode.REARRANGE)
            .let {
                assertEquals("Stale terminal snapshot", it.description)
                assertEquals(listOf(true, false), it.panes.map { p -> p.focused })
                assertEquals("Pane rearrangement surface", it.edit)
            }
        assertEquals(
            "Live terminal",
            strings
                .desktopTerminalFacts(
                    null,
                    true,
                    area,
                    null,
                    emptyList(),
                    labels,
                    PaneEditMode.NONE,
                )
                .description,
        )
    }

    @Test
    fun inFullscreenTheTitleStepsBetweenTilesAndTheButtonRestores() {
        for ((steps, labels) in
            listOf(
                (true to true) to listOf("Previous tile", "Next tile"),
                (false to true) to listOf("Next tile"),
                (true to false) to listOf("Previous tile"),
                (false to false) to emptyList(),
            )) {
            val nodes =
                strings.desktopNodes(
                    desktop,
                    listOf(
                        facts(
                            "a",
                            desktop,
                            focused = true,
                            fullscreen = true,
                            steps = steps,
                            grip = false,
                        ),
                    ),
                    null,
                    keyboard = false,
                    covered = false,
                )
            val title = nodes.single { it.key == "title:a" }
            assertEquals(labels, title.actions.map { it.first })
            assertTrue(title.actions.map { it.second }.all { it is DesktopNodeAction.Step })
            assertEquals("Restore shell", nodes.single { it.key == "fullscreen:a" }.description)
            assertTrue("no grip in fullscreen", nodes.none { it.key == "grip:a" })
        }
        val steps =
            strings
                .desktopNodes(
                    desktop,
                    listOf(
                        facts("a", desktop, fullscreen = true, steps = true to true, grip = false),
                    ),
                    null,
                    keyboard = false,
                    covered = false,
                )
                .single { it.key == "title:a" }
                .actions
                .map { it.second }
        assertEquals(listOf(DesktopNodeAction.Step(-1), DesktopNodeAction.Step(1)), steps)
    }

    @Test
    fun theFocusedTilesClippingSaysHowAndTheFrontMostDeepestNodeTakesATouch() {
        val clip = ClippedRegion(listOf(ClipEdge.LEFT, ClipEdge.TOP), offscreen = false)
        val nodes =
            strings.desktopNodes(
                desktop,
                listOf(
                    facts("a", PixelRect(0, 0, 300, 400)),
                    facts("b", PixelRect(200, 0, 300, 400)),
                ),
                "shell" to clip,
                keyboard = false,
                covered = false,
            )
        nodes
            .single { it.key == "clip" }
            .let {
                assertEquals("Clipped shell", it.description)
                assertEquals("Partly clipped: left, above. Use Locate to reveal it.", it.state)
                assertEquals(desktop, it.bounds)
            }
        // b lies over a: its chip, then its body; a's chip where b doesn't cover it; the desktop
        // elsewhere.
        assertEquals("chip:b", nodes.at(210f, 10f)?.key)
        assertEquals("tile:b", nodes.at(250f, 200f)?.key)
        assertEquals("chip:a", nodes.at(10f, 10f)?.key)
        assertEquals(DESKTOP_NODE, nodes.at(700f, 500f)?.key)
        assertNull(nodes.at(900f, 10f))
    }

    @Test
    fun nodesAreCutToTheDesktopAndOnesThatDontShowGoWithTheirChildren() {
        // A tile above and left of the desktop: its title bar (and so its chip and button) doesn't
        // show; the rest is cut.
        val nodes =
            strings.desktopNodes(
                desktop,
                listOf(facts("a", PixelRect(-100, -40, 300, 400), focused = true)),
                null,
                keyboard = false,
                covered = false,
                hint = "Hold the left edge" to PixelRect(100, 250, 600, 40),
                error = "Disconnected" to PixelRect(0, 560, 800, 40),
            )
        assertEquals(PixelRect(0, 0, 200, 360), nodes.single { it.key == "tile:a" }.bounds)
        assertTrue(
            nodes.none { it.key == "title:a" || it.key == "chip:a" || it.key == "fullscreen:a" },
        )
        assertEquals(PixelRect(152, 312, 48, 48), nodes.single { it.key == "grip:a" }.bounds)
        // An empty page's hint, and the workspace's error, a live region.
        nodes
            .single { it.key == "hint" }
            .let {
                assertEquals("Hold the left edge", it.text)
                assertEquals(DESKTOP_NODE, it.parent)
            }
        nodes
            .single { it.key == "error" }
            .let {
                assertEquals("Disconnected", it.text)
                assertTrue(it.live)
            }
        // Where two rects overlap.
        assertEquals(PixelRect(5, 5, 5, 5), PixelRect(0, 0, 10, 10).cut(PixelRect(5, 5, 20, 20)))
        assertNull(PixelRect(0, 0, 10, 10).cut(PixelRect(10, 0, 5, 5)))
    }

    @Test
    fun closedStaleTerminalAndDismissedRetryNoticeKeepStableAccessibilityIdentity() {
        val live = TerminalUiState.Live("work", 2u, false)
        val stale = com.tntmux.core.workspace.StaleTerminal(live, 1_000L)
        val area = PixelRect(0, 48, 300, 252)
        val panes =
            listOf(
                DesktopPaneShown(1u, PixelRect(0, 48, 150, 252), 20f, emptyList()),
                DesktopPaneShown(2u, PixelRect(150, 48, 150, 252), 20f, emptyList()),
            )
        val closedFacts =
            strings.desktopTerminalFacts(
                TerminalUiState.Closed(com.tntmux.ffi.CloseReason.REMOTE_EXIT, stale),
                interactive = false,
                area = area,
                clip = null,
                panes = panes,
                labels = mapOf(1uL to "shell", 2uL to "logs"),
                edit = PaneEditMode.NONE,
            )
        assertEquals("Stale terminal snapshot", closedFacts.description)
        assertFalse(closedFacts.panes.first { it.id == 1uL }.focused)
        assertTrue(closedFacts.panes.first { it.id == 2uL }.focused)

        // A dismissed disconnected tile's retry status notice keeps one RETRY_TEXT accessibility
        // node key across countdown ticks, host checks, and active in-flight reconnect attempts.
        val painter = DesktopChromePainter(RuntimeEnvironment.getApplication())
        val saved =
            com.tntmux.core.model.SavedTile(
                "a",
                "h",
                "fp",
                1u,
                com.tntmux.core.model.SessionTargetIdentity(1u, 2u, 3u),
                bounds = com.tntmux.core.model.TileRect(0f, 0f, 300f, 300f),
            )
        val tile =
            DesktopTileLayout(
                saved,
                0,
                PixelRect(0, 0, 300, 300),
                48,
                1f,
                focused = true,
                exposed = true,
                partial = false,
            )
        fun noticeNode(state: TerminalUiState): DesktopNode {
            painter.beginFrame()
            painter.notices(
                tile,
                listOf(strings.disconnectedNotice(state, 1_001L)),
                null,
                desktop,
            )
            val painted = painter.endFrame()
            return strings
                .desktopNodes(
                    desktop,
                    listOf(
                        facts(
                            "a",
                            tile.rect,
                            texts = painted.tiles.getValue("a").texts,
                        ),
                    ),
                    null,
                    keyboard = false,
                    covered = false,
                )
                .single { it.key.startsWith("text:") }
        }
        val counting =
            noticeNode(
                TerminalUiState.Reconnecting(
                    live,
                    1_000L,
                    inFlight = false,
                    errorMessage = "lost",
                    retry = com.tntmux.core.workspace.AutoRetry(nextAttemptAtMillis = 5_000L),
                ),
            )
        val checking =
            noticeNode(
                TerminalUiState.Reconnecting(
                    live,
                    1_000L,
                    inFlight = false,
                    errorMessage = "lost",
                    retry = com.tntmux.core.workspace.AutoRetry(),
                ),
            )
        val attaching =
            noticeNode(
                TerminalUiState.Reconnecting(
                    live,
                    1_000L,
                    inFlight = true,
                    errorMessage = null,
                    retry = null,
                ),
            )
        assertEquals("text:a:retry:1", counting.key)
        assertEquals(counting.key, checking.key)
        assertEquals(counting.key, attaching.key)
        assertEquals("Reconnecting · Next attempt in 4 s.", counting.text)
        assertEquals("Reconnecting · Connecting…", checking.text)
        assertEquals("Reconnecting · Connecting…", attaching.text)
    }
}
