package com.tntmux.feature.desktop

import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.terminal.gl.TerminalReadRow
import kotlin.math.roundToInt

/**
 * A node of the desktop's accessibility tree (docs/rendering.md, "UI-thread rules"): its [key] is
 * the same across frames for the same thing; its [parent]'s key, or none for the desktop itself;
 * its [bounds] on the desktop; its [description] or [text], its [state], whether it is [selected],
 * what a [click] does, its custom [actions] by label, whether it is a polite [live] region, and
 * whether it is a [button], [enabled] or not.
 */
internal data class DesktopNode(
    val key: String,
    val parent: String?,
    val bounds: PixelRect,
    val description: String? = null,
    val text: String? = null,
    val state: String? = null,
    val selected: Boolean = false,
    val click: DesktopNodeAction? = null,
    val actions: List<Pair<String, DesktopNodeAction.Custom>> = emptyList(),
    val live: Boolean = false,
    val enabled: Boolean = true,
    val button: Boolean = click != null,
)

/** What a node's click or custom action does on the desktop. */
internal sealed interface DesktopNodeAction {
    /** Custom actions keep their Android IDs when their labels change with the language. */
    sealed class Custom(val accessibilityId: Int) : DesktopNodeAction

    data object OpenDrawer : Custom(R.id.desktop_action_open_drawer)

    data object ShowKeyboard : Custom(R.id.desktop_action_show_keyboard)

    data class Focus(val tileId: String) : Custom(R.id.desktop_action_focus_tile)

    data class Menu(val tileId: String) : DesktopNodeAction

    data class Fullscreen(val tileId: String) : DesktopNodeAction

    data class Match(val tileId: String) : Custom(R.id.desktop_action_match_size)

    data class Step(val direction: Int) :
        Custom(
            if (direction < 0) R.id.desktop_action_previous_tile else R.id.desktop_action_next_tile,
        )

    data class Control(val tileId: String, val control: TileControl) : DesktopNodeAction

    data class Line(
        val tileId: String,
        val pane: ULong,
        val row: Int,
        val stamp: Long,
        val kind: LineAction,
    ) : Custom(kind.accessibilityId)
}

/**
 * What a terminal line's action does (AccessibilityOverlay's); a jump goes [forward] or back, to a
 * prompt or [output].
 */
internal enum class LineAction(
    val labelId: Int,
    val accessibilityId: Int,
    val forward: Boolean = true,
    val output: Boolean = false,
) {
    COPY(R.string.desktop_copy_line, R.id.desktop_action_copy_line),
    READ_OUTPUT(R.string.desktop_read_last_output, R.id.desktop_action_read_last_output),
    NEXT_PROMPT(R.string.desktop_jump_to_next_prompt, R.id.desktop_action_jump_to_next_prompt),
    PREVIOUS_PROMPT(
        R.string.desktop_jump_to_previous_prompt,
        R.id.desktop_action_jump_to_previous_prompt,
        forward = false,
    ),
    NEXT_OUTPUT(
        R.string.desktop_jump_to_next_output,
        R.id.desktop_action_jump_to_next_output,
        output = true,
    ),
    OPEN_LINK(R.string.desktop_open_line_link, R.id.desktop_action_open_line_link),
}

/**
 * A shown pane as its tile's terminal gives it: where it lies ([at], uncut), its rows [cellHeight]
 * tall as they read aloud ([rows], none unless terminal text is read), and the focused pane's
 * [live] region text.
 */
internal data class DesktopPaneShown(
    val id: ULong,
    val at: PixelRect,
    val cellHeight: Float = 0f,
    val rows: List<TerminalReadRow> = emptyList(),
    val live: String? = null,
)

/**
 * A pane of a shown terminal: its [label], which is the pane's title, where it shows ([bounds]),
 * whether it's [focused], and its rows and live region as its terminal shows them ([shown]).
 */
internal data class DesktopPaneFacts(
    val id: ULong,
    val label: String,
    val bounds: PixelRect,
    val focused: Boolean,
    val shown: DesktopPaneShown = DesktopPaneShown(id, bounds),
)

/**
 * Something drawn in a tile that reads aloud, where it shows: a block of [text], or with a
 * [control] a button labelled [text], acting while [enabled]; a [pane]'s history label. A text is
 * the [source]'s (the body, the notices, the switch error or a pane's history), which with what it
 * says names it from frame to frame; a button is its control's.
 */
internal data class DesktopChromeText(
    val bounds: PixelRect,
    val text: String,
    val control: TileControl? = null,
    val enabled: Boolean = true,
    val pane: ULong? = control?.pane,
    val source: String = "",
)

/** What the window switch's error is drawn as: the tile's, not its terminal's. */
internal const val SWITCH_TEXT = "switch"
/** An automatic retry's status line, which counts down: read under one name, whatever it says. */
internal const val RETRY_TEXT = "retry"

/**
 * A shown tile's terminal: its [description] (live, refreshing, or a stale snapshot) over its
 * [area], its grid's [clip], its [panes], and a pane edit's overlay ([edit]).
 */
internal data class DesktopTerminalFacts(
    val description: String,
    val area: PixelRect,
    val clip: ClippedRegion?,
    val panes: List<DesktopPaneFacts>,
    val edit: String?,
)

/**
 * Returns a shown terminal's facts for the accessibility tree. For its [state], the description is
 * `Live terminal`, or `Refreshing terminal` while it isn't [interactive], with its focused pane
 * selected. A reconnecting or closed terminal with retained buffers is a `Stale terminal snapshot`,
 * with its last live pane selected. The facts also hold its [area] and its grid's [clip], its
 * [panes] where they show in the area, titled by [labels], and the overlay while its panes are
 * edited ([edit]).
 */
internal fun DesktopStrings.desktopTerminalFacts(
    state: TerminalUiState?,
    interactive: Boolean,
    area: PixelRect,
    clip: ClippedRegion?,
    panes: List<DesktopPaneShown>,
    labels: Map<ULong, String>,
    edit: PaneEditMode,
): DesktopTerminalFacts {
    val (description, focused) =
        when (state) {
            is TerminalUiState.Reconnecting -> staleTerminalSnapshot to state.lastLive.paneId
            is TerminalUiState.Closed -> staleTerminalSnapshot to state.stale?.live?.paneId
            is TerminalUiState.Live ->
                (if (interactive) liveTerminal else refreshingTerminal) to state.paneId
            else -> liveTerminal to null
        }
    return DesktopTerminalFacts(
        description,
        area,
        clip,
        panes.mapNotNull { pane ->
            pane.at.cut(area)?.let {
                DesktopPaneFacts(
                    pane.id,
                    labels[pane.id] ?: this.pane,
                    it,
                    pane.id == focused,
                    pane,
                )
            }
        },
        when (edit) {
            PaneEditMode.RESIZE -> paneDividerHandles
            PaneEditMode.REARRANGE -> paneRearrangementSurface
            PaneEditMode.NONE -> null
        },
    )
}

/**
 * A shown [tile] as the tree describes it: its [title] and [host] (empty when the title is the
 * host), where its [chip], Fullscreen [button] and [grip] (the focused tile's alone, and none in
 * fullscreen) lie, whether its chip and button act ([editable]), whether the desktop is fullscreen
 * on it ([fullscreen]) and then whether Previous tile and Next tile act ([steps]), its grip
 * [notice] and frame-rate [rate] label with where each lies, its [terminal], whether its body is
 * the reconnect status over it ([overlay]), what its body, notices and histories say ([texts]), and
 * the [program] its chip names.
 */
internal data class DesktopTileFacts(
    val tile: DesktopTileLayout,
    val title: String,
    val host: String,
    val chip: PixelRect?,
    val button: PixelRect,
    val grip: PixelRect?,
    val editable: Boolean,
    val fullscreen: Boolean,
    val steps: Pair<Boolean, Boolean>?,
    val notice: Pair<String, PixelRect>?,
    val rate: Pair<String, PixelRect>?,
    val terminal: DesktopTerminalFacts?,
    val overlay: Boolean,
    val texts: List<DesktopChromeText>,
    val program: String = "",
)

/**
 * Returns a tile's description for accessibility: `<title>, <host>`, or the title alone when [host]
 * is empty.
 */
internal fun DesktopStrings.desktopTileDescription(title: String, host: String) =
    if (host.isEmpty()) title else resources.getString(R.string.desktop_tile_with_host, title, host)

/**
 * Returns the desktop's accessibility tree:
 * - The `Virtual desktop` node, with the `Open workspace menu` action, and `Show keyboard` while
 *   the keyboard can be pulled up ([keyboard]).
 * - Each shown tile, back to front, described as `<title>, <host>` and selected when focused. An
 *   unfocused tile has the Focus tile action while it's editable. With each tile come its title bar
 *   (`Move <title>`, with Previous tile and Next tile in fullscreen while they act), its chip
 *   (`Tile menu for <title>`), its Fullscreen or Restore button, the focused tile's grip (`Resize
 *   <title>`, with Match other tmux client size), its grip notice as a live region, and its
 *   frame-rate mark.
 * - Each tile's terminal (`Live terminal`, `Refreshing terminal`, or `Stale terminal snapshot`),
 *   its grid's clipping (`Terminal grid`), its panes, titled and selected when focused, and a pane
 *   edit's overlay. A stale terminal has the reconnect status over it. What the tile's body,
 *   notices, and history labels say reads aloud too, with their buttons. A history label's Live
 *   button is described as `Live` followed by its pane's title.
 * - The focused tile when the desktop's edges cut it ([focusedClip]): its label and its clipping.
 * - An empty page's [hint], and the workspace's [error] in fullscreen as a live region, each where
 *   it lies.
 *
 * Each node is cut to the desktop, and a node that doesn't show goes with its children. The tree is
 * empty while a panel or the drawer covers the desktop ([covered]), because their own semantics
 * stand for it.
 */
internal fun DesktopStrings.desktopNodes(
    desktop: PixelRect,
    tiles: List<DesktopTileFacts>,
    focusedClip: Pair<String, ClippedRegion>?,
    keyboard: Boolean,
    covered: Boolean,
    hint: Pair<String, PixelRect>? = null,
    error: Pair<String, PixelRect>? = null,
): List<DesktopNode> {
    if (covered) return emptyList()
    val out = ArrayList<DesktopNode>()
    out +=
        DesktopNode(
            DESKTOP_NODE,
            null,
            desktop,
            description = virtualDesktop,
            actions =
                listOfNotNull(
                    openWorkspaceMenu to DesktopNodeAction.OpenDrawer,
                    (showKeyboard to DesktopNodeAction.ShowKeyboard).takeIf { keyboard },
                ),
        )
    for (t in tiles) {
        val r = t.tile.rect
        val id = t.tile.tile.id
        val tile = "tile:$id"
        val title = "title:$id"
        // Only the focused tile has a grip: another is focused first, as a tap on it does.
        out +=
            DesktopNode(
                tile,
                DESKTOP_NODE,
                r,
                description = desktopTileDescription(t.title, t.host),
                selected = t.tile.focused,
                actions =
                    listOfNotNull(
                        (focusTile to DesktopNodeAction.Focus(id)).takeIf {
                            !t.tile.focused && t.editable
                        },
                    ),
            )
        out +=
            DesktopNode(
                title,
                tile,
                PixelRect(r.left, r.top, r.width, minOf(t.tile.bar, r.height)),
                description = resources.getString(R.string.desktop_move, t.title),
                actions =
                    t.steps.let { steps ->
                        listOfNotNull(
                            (previousTile to DesktopNodeAction.Step(-1)).takeIf {
                                steps?.first == true
                            },
                            (nextTile to DesktopNodeAction.Step(1)).takeIf {
                                steps?.second == true
                            },
                        )
                    },
            )
        t.chip?.let { chip ->
            out +=
                DesktopNode(
                    "chip:$id",
                    title,
                    chip,
                    description = resources.getString(R.string.desktop_tile_menu_for, t.title),
                    text =
                        listOf(t.program, t.title, t.host)
                            .filter { it.isNotEmpty() }
                            .joinToString("  "),
                    click = DesktopNodeAction.Menu(id).takeIf { t.editable },
                    enabled = t.editable,
                    button = true,
                )
        }
        out +=
            DesktopNode(
                "fullscreen:$id",
                title,
                t.button,
                description =
                    resources.getString(
                        if (t.fullscreen) R.string.desktop_restore_tile
                        else R.string.desktop_fullscreen_tile,
                        t.title,
                    ),
                click = DesktopNodeAction.Fullscreen(id).takeIf { t.editable },
                enabled = t.editable,
                button = true,
            )
        t.grip?.let { grip ->
            out +=
                DesktopNode(
                    "grip:$id",
                    tile,
                    grip,
                    description = resources.getString(R.string.desktop_resize, t.title),
                    actions = listOf(matchClientSize to DesktopNodeAction.Match(id)),
                )
        }
        t.notice?.let { (text, at) ->
            out += DesktopNode("notice:$id", tile, at, text = text, live = true)
        }
        t.rate?.let { (label, at) ->
            out +=
                DesktopNode(
                    "rate:$id",
                    tile,
                    at,
                    description =
                        resources.getString(
                            R.string.desktop_frame_rate_description,
                            t.title,
                            label,
                        ),
                )
        }
        val terminal =
            t.terminal?.let { term ->
                val key = "terminal:$id"
                out += DesktopNode(key, tile, term.area, description = term.description)
                term.clip?.let { clip ->
                    out +=
                        DesktopNode(
                            "grid:$id",
                            key,
                            term.area,
                            description = terminalGrid,
                            state =
                                resources.getString(
                                    R.string.desktop_clipped_grid_instruction,
                                    describe(clip),
                                ),
                        )
                }
                for (p in term.panes) {
                    val pane = "pane:$id:${p.id}"
                    out +=
                        DesktopNode(
                            pane,
                            key,
                            p.bounds,
                            description = p.label,
                            selected = p.focused,
                        )
                    // The focused pane's last lines, announced as they settle; then its lines, in
                    // front of it.
                    p.shown.live
                        ?.takeIf { it.isNotBlank() }
                        ?.let {
                            out +=
                                DesktopNode(
                                    "output:$id:${p.id}",
                                    pane,
                                    p.bounds,
                                    text = it,
                                    live = true,
                                )
                        }
                    p.shown.rows.forEachIndexed { row, line ->
                        val top = p.shown.at.top + (row * p.shown.cellHeight).roundToInt()
                        val bottom = p.shown.at.top + ((row + 1) * p.shown.cellHeight).roundToInt()
                        PixelRect(p.shown.at.left, top, p.shown.at.width, bottom - top)
                            .cut(p.bounds)
                            ?.let { at ->
                                // Named by its line, as termlib's AccessibilityOverlay keys its
                                // lines, so output that moves
                                // the line renames its node.
                                out +=
                                    DesktopNode(
                                        desktopLineKey(id, p.id, row, line.stamp),
                                        pane,
                                        at,
                                        text = line.text,
                                        actions =
                                            LineAction.entries
                                                .filter {
                                                    (it != LineAction.NEXT_OUTPUT || line.output) &&
                                                        (it != LineAction.OPEN_LINK ||
                                                            line.links.isNotEmpty())
                                                }
                                                .map {
                                                    lineActions.getValue(it) to
                                                        DesktopNodeAction.Line(
                                                            id,
                                                            p.id,
                                                            row,
                                                            line.stamp,
                                                            it,
                                                        )
                                                },
                                    )
                            }
                    }
                }
                term.edit?.let { out += DesktopNode("edit:$id", key, term.area, description = it) }
                key
            }
        // The body over a stale terminal is the reconnect status; else what it says is the
        // terminal's, or the tile's.
        val body =
            if (t.overlay)
                "status:$id"
                    .also {
                        out += DesktopNode(it, tile, t.tile.content, description = reconnectStatus)
                    }
            else terminal ?: tile
        // A pane's history label belongs to its pane while the pane shows, and the switch error
        // belongs to the tile.
        val panes =
            t.terminal
                ?.panes
                .orEmpty()
                .filter { it.bounds.cut(desktop) != null }
                .associateBy { it.id }
        val places = HashMap<String, Int>()
        for (x in t.texts) {
            val pane = x.pane?.let(panes::get)
            val parent =
                pane?.let { "pane:$id:${it.id}" } ?: if (x.source == SWITCH_TEXT) tile else body
            out +=
                if (x.control == null) {
                    // A pane's history label by its pane, a retry's countdown by its source; others
                    // by what they say (and
                    // which of its repeats it is), so texts coming and going rename none.
                    val name =
                        if (x.pane != null || x.source == RETRY_TEXT) x.source
                        else "${x.source}:${x.text}"
                    DesktopNode(
                        "text:$id:$name:${places.merge(name, 1, Int::plus)}",
                        parent,
                        x.bounds,
                        text = x.text,
                    )
                } else
                    DesktopNode(
                        "button:$id:${x.control.action}:${x.control.pane}",
                        parent,
                        x.bounds,
                        description =
                            pane?.let {
                                resources.getString(R.string.desktop_pane_control, x.text, it.label)
                            },
                        text = x.text,
                        click = DesktopNodeAction.Control(id, x.control).takeIf { x.enabled },
                        enabled = x.enabled,
                        button = true,
                    )
        }
    }
    focusedClip?.let { (label, clip) ->
        out +=
            DesktopNode(
                "clip",
                DESKTOP_NODE,
                desktop,
                description = resources.getString(R.string.desktop_clipped_tile, label),
                state = resources.getString(R.string.desktop_locate_clipped_tile, describe(clip)),
            )
    }
    hint?.let { (text, at) -> out += DesktopNode("hint", DESKTOP_NODE, at, text = text) }
    error?.let { (text, at) ->
        out += DesktopNode("error", DESKTOP_NODE, at, text = text, live = true)
    }
    // Parents come before their children: a node shows where it and its parent do.
    val shown = HashSet<String>()
    return out.mapNotNull { node ->
        node.bounds
            .cut(desktop)
            ?.takeIf { node.parent == null || node.parent in shown }
            ?.let { node.copy(bounds = it).also { shown += it.key } }
    }
}

/**
 * Returns the desktop's accessibility tree ([desktopNodes]) for the [scene], with the chrome where
 * the frame drew it ([painted]). The tree is empty without a workspace.
 * - Each tile that the scene's layout exposes has the title and host of its [names]. Its chip, grip
 *   notice, frame-rate label, and texts lie where they were drawn. Its Fullscreen or Restore button
 *   lies at its title bar's end, and outside fullscreen, the focused tile has its grip. Sizes scale
 *   by [density].
 * - A tile is editable while the workspace isn't [exiting], and in fullscreen only the fullscreen
 *   tile is, with Previous tile and Next tile as [steps] says.
 * - Each tile's terminal is as its [terminals] entry says, with the reconnect status over it while
 *   its body is that overlay, and its chip names its program from [programs].
 * - The focused tile's clipping is the scene's, and the empty page's hint and the fullscreen
 *   workspace error are where the frame drew them.
 *
 * The [keyboard] and [covered] flags are as [desktopNodes] takes them.
 */
internal fun DesktopStrings.desktopTree(
    scene: DesktopScene,
    painted: PaintedChrome,
    names: Map<String, TileNames>,
    exiting: Boolean,
    steps: Pair<Boolean, Boolean>?,
    terminals: Map<String, () -> DesktopTerminalFacts>,
    programs: Map<String, String>,
    density: Float,
    keyboard: Boolean,
    covered: Boolean,
): List<DesktopNode> {
    val layout = scene.layout ?: return emptyList()
    val fullscreen = layout.fullscreen
    val facts =
        layout.tiles
            .filter { it.exposed }
            .map { tile ->
                val id = tile.tile.id
                val r = tile.rect
                val bar = minOf(tile.bar, r.height)
                val button = (FULLSCREEN_BUTTON_DP * density * tile.chromeScale).roundToInt()
                val grip = (GRIP_TOUCH_DP * density).roundToInt()
                val gripHeight = minOf(grip, r.height - bar)
                val drawn = painted.tiles[id]
                DesktopTileFacts(
                    tile,
                    names.getValue(id).label,
                    names.getValue(id).host,
                    drawn?.chip,
                    PixelRect(r.left + r.width - button, r.top, button, bar),
                    PixelRect(
                            r.left + r.width - grip,
                            r.top + r.height - gripHeight,
                            grip,
                            gripHeight,
                        )
                        .takeIf { fullscreen == null && tile.focused },
                    editable = !exiting && (fullscreen == null || fullscreen == id),
                    fullscreen = fullscreen == id,
                    steps = steps.takeIf { fullscreen == id && !exiting },
                    notice = drawn?.notice,
                    rate = drawn?.rate,
                    terminal = terminals[id]?.invoke(),
                    overlay = scene.tiles[id]?.body?.overlay == true,
                    texts = drawn?.texts.orEmpty(),
                    program = programs[id].orEmpty(),
                )
            }
    return desktopNodes(
        scene.desktop,
        facts,
        scene.focusedClip?.let { clip ->
            names.getValue(layout.tiles.first { it.focused }.tile.id).label to clip
        },
        keyboard,
        covered,
        painted.message,
        painted.error,
    )
}

/**
 * The front-most node at ([x], [y]) on the desktop with no child of its own there (later nodes lie
 * in front).
 */
internal fun List<DesktopNode>.at(x: Float, y: Float): DesktopNode? {
    val hit = filter { it.bounds.contains(x, y) && it.key != "clip" }
    // A node another hit names as its parent is behind that child: the deepest, front-most one
    // wins.
    val parents = hit.mapNotNullTo(HashSet()) { it.parent }
    return hit.lastOrNull { it.key !in parents }
}

/** The key of [tile]'s [pane]'s line stamped [stamp] showing at [row]. */
internal fun desktopLineKey(tile: String, pane: ULong, row: Int, stamp: Long) =
    "line:$tile:$pane:$row:$stamp"

/** The tree's own node: the desktop. */
internal const val DESKTOP_NODE = "desktop"
