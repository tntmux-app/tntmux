package com.tntmux.feature.desktop

import com.tntmux.core.input.retainRequestedInput
import com.tntmux.core.model.SavedTile
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.TerminalWindowFrame
import com.tntmux.core.workspace.fontDp
import com.tntmux.core.workspace.staleEpochMillis
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * A tile's terminal as its controller has it this frame, which [desktopScene] places: its [state],
 * whether it shows in the [foreground], its window's [frame] as last read, whether its window is
 * [switching], whether it is [interactive] (it takes no keys while it refreshes), and whether a
 * pane edit runs on it ([editing]). A tile without a controller has the defaults. The tile's chrome
 * shows its [body], if any, and its [notices], and its terminal shows its pane's [selection], if
 * any.
 */
internal class TileInput(
    val state: TerminalUiState? = null,
    val foreground: Boolean = true,
    val frame: TerminalWindowFrame? = null,
    val switching: Boolean = false,
    val interactive: Boolean = true,
    val editing: Boolean = false,
    val body: TileBody? = null,
    val notices: List<TileNotice> = emptyList(),
    val selection: SelectionInput? = null,
    val overlayDismissed: Boolean = false,
)

/**
 * Whether this tile shows: while it's exposed, or while it keeps the keyboard's requested input
 * ([retainRequestedInput]) as the workspace isn't [exiting] and nothing is [covering] the desktop.
 */
internal fun DesktopTileLayout.shows(
    keyboardRequested: Boolean,
    exiting: Boolean,
    covering: Boolean,
) = exposed || retainRequestedInput(keyboardRequested, focused, exiting, covering)

/**
 * One frame of the desktop (docs/rendering.md, "The GL desktop"): the [desktop]'s area, the current
 * page's [layout] while a workspace shows, the [tiles] that show, by ID in drawing order, the
 * focused tile whose terminal takes touches ([inTile]), and how the desktop's edges clip the
 * focused tile ([focusedClip]). Above every tile show the workspace's [error] and, while
 * [notificationsOff], the notifications banner. The desktop draws again while a window that shows
 * switches ([spinning]), so that its chip's spinner turns, and at [countdown], by the workspace's
 * clock, when a retrying tile's countdown next shows another second. The accessibility tree reads
 * the terminals' lines while [readsLines]. The first exposed tile in the foreground whose terminal
 * waits for a trust decision on its host's key asks for it ([trust]: the tile's ID and its prompt).
 */
internal class DesktopScene(
    val desktop: PixelRect,
    val layout: DesktopLayout? = null,
    val tiles: Map<String, TileScene> = emptyMap(),
    val inTile: String? = null,
    val focusedClip: ClippedRegion? = null,
    val error: String? = null,
    val notificationsOff: Boolean = false,
    val spinning: Boolean = false,
    val countdown: Long? = null,
    val readsLines: Boolean = false,
    val trust: Pair<String, TerminalUiState.TrustPrompt>? = null,
) {
    /**
     * This scene on another [desktop] area, which shows until the next frame lays its tiles out.
     */
    fun on(desktop: PixelRect) =
        DesktopScene(
            desktop,
            layout,
            tiles,
            inTile,
            focusedClip,
            error,
            notificationsOff,
            spinning,
            countdown,
            readsLines,
            trust,
        )
}

/**
 * A [tile] that shows, and its terminal:
 * - [live] while it's live, reconnecting, or closed with retained stale buffers in the foreground;
 * - [scrolls] while it's focused, the workspace isn't exiting, and nothing covers the desktop,
 *   [takesInput] while it also takes remote keys and touches, and [allowsLocalInspect] while it
 *   either takes remote input or shows a dismissed stale frame for local inspection;
 * - [editing] while a pane edit's buttons take a [row] at the top of its content;
 * - [content], the terminal area below the title bar and that row;
 * - while it's live, its window's [frame], the [panes] as they lie in [content], the [metrics] that
 *   a resize starts from, and how [content] clips its grid ([clip]);
 * - while its grid pans (live or a dismissed stale frame, with no pane edit), the [pan] it takes
 *   from this frame, and on the focused tile, where its pan [marks] take a finger. Otherwise [pan]
 *   is null: the grid's pan waits;
 * - its [body], if any, and its [notices], from its [TileInput];
 * - while [allowsLocalInspect] holds with no pane edit, where its [TileInput]'s [selection] shows,
 *   if any.
 */
internal class TileScene(
    val tile: DesktopTileLayout,
    val live: Boolean,
    val scrolls: Boolean,
    val takesInput: Boolean,
    val editing: Boolean,
    val row: Int,
    val content: PixelRect,
    val frame: TerminalWindowFrame?,
    val panes: DesktopPanes?,
    val metrics: WindowRenderMetrics?,
    val clip: ClippedRegion?,
    val pan: GridPan?,
    val marks: List<Pair<PixelRect, ClipEdge>>,
    val body: TileBody?,
    val notices: List<TileNotice>,
    val selection: SelectionGeometry?,
    val allowsLocalInspect: Boolean = takesInput,
)

/**
 * Returns the scene that the [layout] makes on the [desktop], with each tile's terminal as its
 * [inputs] say.
 *
 * Each tile that [shows] has a [TileScene]. One that is live in the foreground lays its window's
 * panes out in its content area ([desktopPanes]). Fullscreen fits the tile's own text size at its
 * [fullscreenScales] scale, and a tile on the desktop keeps its text size where it fits, or shows a
 * resize's own from [resizes]. A pane edit takes an [editRow] above the terminal, and holds the
 * grid unpanned, while other grids keep their [pans]. Cells are [measure]d, and text sizes are
 * [snap]ped. The desktop's edges clip the focused tile, except in fullscreen, whose strip moves
 * tiles under a swipe, or while a gesture is [moving] the camera, whose preview moves the desktop
 * under the fingers.
 *
 * The error is a bound action's [actionError], the latest, or else the [workspaceError]. The
 * notifications banner shows while notifications aren't [notificationsGranted] and the workspace
 * isn't [idle]. A tile whose body shows counts down to its retry by the workspace's clock, which
 * reads [now]. A pane's selection shows over its text ([selectionGeometry]) while its tile takes
 * input. It doesn't show during a pane edit, whose terminal takes no touches.
 *
 * The accessibility tree reads the terminals' lines while a service is [listening], only for a
 * screen reader that is [exploring] by touch, or for every service with [linesForAll].
 */
internal fun desktopScene(
    desktop: PixelRect,
    layout: DesktopLayout,
    inputs: Map<String, TileInput>,
    exiting: Boolean,
    covering: Boolean,
    keyboardRequested: Boolean,
    density: Float,
    editRow: Int,
    fullscreenScales: Map<String, Float>,
    resizes: Map<String, SavedTile>,
    pans: Map<String, GridPan>,
    measure: (Float) -> Pair<Float, Float>,
    snap: (Float) -> Float,
    moving: Boolean,
    now: Long,
    actionError: String?,
    workspaceError: String?,
    notificationsGranted: Boolean,
    idle: Boolean,
    listening: Boolean,
    exploring: Boolean,
    linesForAll: Boolean,
): DesktopScene {
    val tiles = LinkedHashMap<String, TileScene>()
    var inTile: String? = null
    var spinning = false
    var countdown: Long? = null
    var trust: Pair<String, TerminalUiState.TrustPrompt>? = null
    for (tile in layout.tiles) {
        if (!tile.shows(keyboardRequested, exiting, covering)) continue
        val id = tile.tile.id
        val input = inputs[id] ?: TileInput()
        val state = input.state
        val liveTerminal = state is TerminalUiState.Live
        val hasStaleFrame = state.staleEpochMillis() != null
        val live = (liveTerminal || hasStaleFrame) && input.foreground
        val frame = input.frame?.takeIf { live }
        val staleVisible = live && !liveTerminal && frame != null && input.overlayDismissed
        if (input.switching) spinning = true
        if (
            trust == null &&
                tile.exposed &&
                input.foreground &&
                state is TerminalUiState.TrustPrompt
        )
            trust = id to state
        if (tile.exposed && (input.body != null || staleVisible))
            nextRetryTick(state, now)?.let { countdown = minOf(it, countdown ?: it) }
        // The focused tile's terminal scrolls its history while the workspace isn't exiting and no
        // panel covers the desktop. It takes remote input only while live and not switching windows
        // or refreshing. When the user hides the reconnect overlay over a stale frame, it allows
        // local inspection (scrolling, panning, selection, and links) while keeping remote input
        // off.
        val scrolls = tile.focused && !exiting && !covering
        val takesInput = scrolls && liveTerminal && !input.switching && input.interactive
        val allowsLocalInspect = takesInput || (scrolls && staleVisible)
        // A pane edit's buttons take a row at the top of the tile's content, and its terminal and
        // notices sit below it.
        val editing = frame != null && liveTerminal && input.editing
        val row = if (editing) editRow else 0
        val content =
            tile.content.let {
                PixelRect(it.left, it.top + row, it.width, (it.height - row).coerceAtLeast(0))
            }
        var panes: DesktopPanes? = null
        var metrics: WindowRenderMetrics? = null
        var clip: ClippedRegion? = null
        var pan: GridPan? = null
        var marks = emptyList<Pair<PixelRect, ClipEdge>>()
        var selection: SelectionGeometry? = null
        if (frame != null) {
            // Fullscreen fits its own temporary grid. A tile on the desktop keeps its text size
            // where it fits, and a resize in progress shows its own.
            val anchored =
                if (layout.fullscreen != null)
                    tile.tile.fullscreenFontPixels(fullscreenScales[id] ?: 1f, density, measure)
                else (resizes[id] ?: tile.tile).fontDp()?.times(density * layout.camera.zoom)
            // The grid's pan, or none during a pane edit, whose overlay lies over the whole grid.
            val placed =
                desktopPanes(
                    frame,
                    content,
                    anchored,
                    measure,
                    if (editing) GridPan.NONE else pans[id] ?: GridPan.NONE,
                    allowAnchorFitSlack = layout.fullscreen == null,
                    snap = snap,
                )
            val (cellWidth, cellHeight) = measure(placed.rendered)
            panes = placed
            metrics =
                WindowRenderMetrics(
                    frame.grid,
                    placed.rendered,
                    cellWidth,
                    cellHeight,
                    content.width,
                    content.height,
                )
            // Touches work the terminal while the tile is live (or viewing a dismissed stale frame)
            // and no pane is being edited; a reconnecting tile's cover takes them while shown.
            if (scrolls && (liveTerminal || staleVisible) && !editing) inTile = id
            // A grid larger than its terminal area is clipped there. A live grid or a dismissed
            // stale grid pans; during a pane edit or while a reconnect overlay covers the tile,
            // the pan waits until it ends, and its marks take no finger meanwhile.
            val (panX, panY) = panPixels(placed.pan, placed.cellWidth, placed.cellHeight)
            clip =
                clippedRegion(
                    PixelRect(
                        -panX,
                        -panY,
                        ceil(placed.cellWidth * frame.grid.columns).toInt(),
                        ceil(placed.cellHeight * frame.grid.rows).toInt(),
                    ),
                    content.width,
                    content.height,
                )
            if (!editing && (liveTerminal || staleVisible)) {
                pan = placed.pan
                if (tile.focused)
                    marks =
                        clip?.edges.orEmpty().map {
                            panMarkRect(content, it, (GRIP_TOUCH_DP * density).roundToInt()) to it
                        }
            }
            if (allowsLocalInspect && !editing)
                selection =
                    input.selection?.let { shown ->
                        placed.panes
                            .firstOrNull { it.pane.snapshot.id == shown.paneId }
                            ?.let { pane ->
                                val grid = pane.pane.snapshot
                                selectionGeometry(
                                    id,
                                    SelectionPane(
                                        pane.left,
                                        pane.top,
                                        placed.cellWidth,
                                        placed.cellHeight,
                                        grid.height.toInt(),
                                        grid.width.toInt(),
                                        pane.width.toFloat(),
                                        pane.height.toFloat(),
                                    ),
                                    shown,
                                    desktop,
                                    density,
                                    content,
                                    canPaste = takesInput,
                                )
                            }
                    }
        }
        tiles[id] =
            TileScene(
                tile,
                live,
                scrolls,
                takesInput,
                editing,
                row,
                content,
                frame,
                panes,
                metrics,
                clip,
                pan,
                marks,
                input.body,
                input.notices,
                selection,
                allowsLocalInspect,
            )
    }
    val focusedClip =
        layout.tiles
            .firstOrNull { it.focused }
            ?.takeIf { layout.fullscreen == null && !moving }
            ?.let { clippedRegion(it.rect, desktop.width, desktop.height) }
    return DesktopScene(
        desktop,
        layout,
        tiles,
        inTile,
        focusedClip,
        actionError ?: workspaceError,
        !notificationsGranted && !idle,
        spinning,
        countdown,
        listening && (exploring || linesForAll),
        trust,
    )
}
