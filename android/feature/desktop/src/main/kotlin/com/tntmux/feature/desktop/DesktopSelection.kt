package com.tntmux.feature.desktop

import android.content.Intent
import android.view.MotionEvent
import com.tntmux.core.workspace.TerminalController
import com.tntmux.programs.ProgramPlugin
import com.tntmux.terminal.gl.TerminalGlDesktopTerminal
import com.tntmux.terminal.gl.TerminalGlDesktopView
import com.tntmux.terminal.gl.TerminalGlSelection
import com.tntmux.terminal.gl.TerminalGlSelectionTouch
import com.tntmux.terminal.termlib.TerminalBreadcrumb
import com.tntmux.terminal.termlib.TerminalDiagnostics
import com.tntmux.terminal.termlib.TerminalFrameRateBoost
import kotlin.math.abs
import kotlin.math.sign
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.connectbot.terminal.ScrollController
import org.connectbot.terminal.SelectionMode

/**
 * How far from a handle's middle a finger still grabs it, and from a line mode's handle, as in
 * termlib.
 */
private const val HANDLE_REACH_DP = 40
private const val LINE_HANDLE_REACH_DP = 24
/**
 * How often a selecting finger near an edge scrolls the history, as termlib's auto-scroll ticks.
 */
private const val EDGE_SCROLL_MS = 16L

/** Owns the desktop selection, its toolbar, and the finger or handle dragging its end. */
internal class DesktopSelection(
    private val gl: TerminalGlDesktopView,
    private val renderer: DesktopRenderer,
    private val popups: DesktopPopups,
    private val scene: StateFlow<DesktopScene>,
    private val clipboard: TerminalClipboard,
    private val controller: (String) -> TerminalController?,
    private val scope: () -> CoroutineScope,
    private val longPress: () -> Unit,
    private val onClear: (String) -> Unit = {},
    private val schedule: () -> Unit,
) : DesktopSelectionHost {
    private val density = gl.resources.displayMetrics.density
    // selected is the pane whose terminal shows a selection, which is termlib's, and the scene
    // places it. handleDrag is a handle's drag.
    var selected: PaneKey? = null
        private set

    // Set when a selection starts: gives the selected pane's plugin at the time the selection
    // copies, or null.
    private var selectionPlugin: (() -> ProgramPlugin?)? = null
    private var handleDrag: SelectionHandleTouch? = null
    // A selecting finger near its pane's top or bottom scrolls the pane's history under it, whether
    // the finger extends
    // the selection or drags a handle. These hold the finger's height in the pane and the pane's
    // height, what selects
    // again there as rows pass, the history it scrolls, and whether any rows passed.
    private var edgeScroll: Job? = null
    private var edgeY = 0f
    private var edgeHeight = 0f
    private var edgeAgain: () -> Unit = {}
    private var edgeHistory: ScrollController? = null
    private var edgeScrolled = false
    private var handleIsFinger = true
    val dragging: Boolean
        get() = handleDrag != null

    fun showToolbar(bar: SelectionBarAt?) {
        popups.selection = bar
    }

    /** Ends any active handle drag without clearing the selection itself. */
    fun endHandleDrag() {
        if (handleDrag == null) return
        handleDrag = null
        endFollow()
        schedule()
    }

    /** The selected pane's selection, while its terminal has one. */
    fun inputFor(tileId: String): SelectionInput? =
        selected
            ?.takeIf { it.tileId == tileId }
            ?.let { key ->
                renderer[key]
                    ?.selection
                    ?.takeIf { it.active }
                    ?.let {
                        val rows = it.rows()
                        val (start, end) = it.ends()
                        SelectionInput(
                            key.paneId,
                            rows,
                            start,
                            end,
                            it.endInView(),
                            it.mode,
                            it.extending,
                            handleDrag != null,
                        )
                    }
            }

    override fun copy() {
        val tile = selected?.tileId
        val text = selectedText()?.takeIf { it.isNotEmpty() } ?: return
        TerminalDiagnostics.breadcrumb(
            TerminalBreadcrumb.SELECTION_COPY,
            arg0 = text.length,
            entityId = tile,
        )
        clipboard.copySelection(text)
        clearSelection()
    }

    override fun paste() {
        val tile = selected?.tileId ?: return
        clearSelection()
        gl.endComposition()
        controller(tile)?.let {
            val result = it.pasteFromClipboard(clipboard::literalText)
            TerminalDiagnostics.breadcrumb(
                TerminalBreadcrumb.SELECTION_PASTE,
                arg0 = result.ordinal,
                entityId = tile,
            )
            showPasteResult(gl.context, result)
        }
    }

    override fun selectAll() = selection { it.selectAll() }

    override fun selectAllVisible() = selection { it.selectAllVisible() }

    override fun cycleMode() = selection { it.cycleMode() }

    override fun share() {
        val tile = selected?.tileId
        val text = selectedText() ?: return
        TerminalDiagnostics.breadcrumb(
            TerminalBreadcrumb.SELECTION_SHARE,
            arg0 = text.length,
            entityId = tile,
        )
        val send =
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        runCatching { gl.context.startActivity(Intent.createChooser(send, null)) }
    }

    private fun selection(change: (TerminalGlSelection) -> Unit) {
        selectedTerminal()?.let { change(it.selection) }
        schedule()
    }

    /**
     * Grabs the selection handle nearest the finger of [event] at ([x], [y]), within
     * [HANDLE_REACH_DP], or [LINE_HANDLE_REACH_DP] in line mode; the start's handle wins a tie. The
     * handle's end then follows the finger from where it grabbed it. Only a finger over the
     * selected tile's terminal ([hit], including its resize grip or clipped-grid marks), while that
     * terminal takes touches, grabs one: the tile's title bar and notices, other tiles, and the
     * desktop keep their touches. Returns whether it grabbed a handle.
     */
    fun grabHandle(
        event: MotionEvent,
        x: Float,
        y: Float,
        hit: DesktopHit,
        touchTile: String?,
    ): Boolean {
        // A handle over a clipped grid's mark or resize grip comes first too.
        val key =
            selected?.takeIf {
                touchTile == it.tileId &&
                    hit.target.beneathMark() == DesktopTarget(it.tileId) &&
                    !hit.covering
            } ?: return false
        val terminal = renderer[key] ?: return false
        val shown = shownSelection(key) ?: return false
        val line = terminal.selection.mode == SelectionMode.LINE
        val reach = (if (line) LINE_HANDLE_REACH_DP else HANDLE_REACH_DP) * density
        val isStart = SelectionHandleTouch.nearest(shown.handles, x, y, reach) ?: return false
        val (row, column) =
            (if (isStart) terminal.selection.ends().first else terminal.selection.ends().second)
                ?: return false
        terminal.selection.grab(isStart, event.eventTime)
        // The drag keeps the offset from the finger to its end's cell (SelectionHandleTouch). The
        // loupe shows that cell at once, and the pane's edges scroll, as in termlib's handle drag.
        val pane = shown.pane
        handleIsFinger = event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
        handleDrag = SelectionHandleTouch.grab(event.getPointerId(0), x, y, pane, row, column, line)
        follow(
            pane.left.toFloat(),
            pane.top.toFloat(),
            pane.cellWidth,
            pane.cellHeight,
            pane.height,
            x - pane.left,
            y - pane.top,
            row,
            column,
            terminal.scrollController,
        ) {
            terminal.selection.drag(row, column)
        }
        schedule()
        return true
    }

    /**
     * Moves a dragged handle in the desktop's touch [step]. Its finger moves its end cell by cell
     * within its pane, and the finger's lift or a cancel ends the drag; other fingers don't move
     * it. The drag and the selection end when the desktop takes the touch, as with three fingers.
     */
    fun dragHandle(event: MotionEvent, step: DesktopTouchStep, paddingLeft: Int, paddingTop: Int) {
        val drag = handleDrag!!
        if (step.decision.mode != DesktopGestureMode.TERMINAL) return clearSelection()
        val index = event.findPointerIndex(drag.pointer)
        if (index < 0) {
            endHandleDrag()
            return
        }
        val terminal = selectedTerminal()
        // The finger keeps the cell it grabbed in the pane as it last showed, and its travel
        // reaches the pane's edges.
        val pane = selected?.let { shownSelection(it)?.pane }
        if (terminal != null && pane != null && event.actionMasked == MotionEvent.ACTION_MOVE) {
            val (row, column) =
                drag.cell(
                    event.getX(index) - paddingLeft,
                    event.getY(index) - paddingTop,
                    pane,
                    handleIsFinger,
                    TerminalGlSelectionTouch.EDGE_INSET_DP * density,
                )
            val x = event.getX(index) - paddingLeft - pane.left
            val y = event.getY(index) - paddingTop - pane.top
            terminal.selection.drag(row, column, event.eventTime)
            val again = { terminal.selection.drag(row, column) }
            follow(
                pane.left.toFloat(),
                pane.top.toFloat(),
                pane.cellWidth,
                pane.cellHeight,
                pane.height,
                x,
                y,
                row,
                column,
                terminal.scrollController,
                again,
            )
        }
        val lifted =
            event.actionMasked == MotionEvent.ACTION_POINTER_UP && event.actionIndex == index
        if (
            lifted ||
                event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            handleDrag = null
            // A still finger's lift undoes its wobble, unless the history scrolled under it.
            if (!endFollow() && handleIsFinger) terminal?.selection?.settle(event.eventTime)
        }
        schedule()
    }

    /** Ends the selection that shows: deselects its text and removes its handles and toolbar. */
    fun clearSelection() {
        hide()
        schedule()
    }

    fun hide() {
        val clearedTile = selected?.tileId
        selectedTerminal()?.selection?.clear()
        endFollow()
        selected = null
        selectionPlugin = null
        handleDrag = null
        popups.selection = null
        clearedTile?.let {
            TerminalDiagnostics.breadcrumb(TerminalBreadcrumb.SELECTION_CLEAR, entityId = it)
            onClear(it)
        }
    }

    private fun selectedTerminal(): TerminalGlDesktopTerminal? = selected?.let { renderer[it] }

    /**
     * Where the scene last showed the selection on [key]'s pane: none once another pane's selection
     * starts, until the next frame shows it.
     */
    private fun shownSelection(key: PaneKey) =
        scene.value.tiles[key.tileId]?.selection?.takeIf { it.paneId == key.paneId }

    /**
     * Returns the selection's text: the copy that the pane's plugin makes of the selected rows,
     * where it makes one (docs/program-plugins.md, "Where it plugs in"), or termlib's text
     * otherwise.
     */
    private fun selectedText(): String? {
        val terminal = selectedTerminal() ?: return null
        return terminal.selection.selectedRows()?.let { selectionPlugin?.invoke()?.copy(it) }
            ?: terminal.selection.text()
    }

    private fun follow(
        pane: PaneTouchTarget,
        x: Float,
        y: Float,
        row: Int,
        column: Int,
        again: () -> Unit,
    ) =
        follow(
            pane.left,
            pane.top,
            pane.cellWidth,
            pane.cellHeight,
            pane.shownHeight,
            x,
            y,
            row,
            column,
            pane.terminal.scrollController,
            again,
        )

    /**
     * Follows the selecting finger at ([x], [y]) in its pane, which lies at ([left], [top]) on the
     * desktop, has cells [cellWidth] by [cellHeight], and shows [height] pixels. The finger works
     * the view's [row] and [column], and the loupe shows that cell beside the finger. Near the
     * pane's top or bottom, the pane's [history] scrolls under the finger every [EDGE_SCROLL_MS],
     * and [again] selects there again as rows pass, as termlib's auto-scroll does.
     */
    private fun follow(
        left: Float,
        top: Float,
        cellWidth: Float,
        cellHeight: Float,
        height: Float,
        x: Float,
        y: Float,
        row: Int,
        column: Int,
        history: ScrollController,
        again: () -> Unit,
    ) {
        // The loupe stays above the extra-keys row, which lies over the surface's bottom.
        gl.magnify(
            left + (column + 0.5f) * cellWidth,
            top + (row + 0.5f) * cellHeight,
            left + x,
            top + y,
            scene.value.desktop.height,
        )
        edgeY = y
        edgeHeight = height
        edgeAgain = again
        edgeHistory = history
        if (edgeScroll != null) return
        edgeScroll =
            scope().launch {
                var passing = 0f
                while (true) {
                    delay(EDGE_SCROLL_MS)
                    val velocity =
                        TerminalGlSelectionTouch.autoScrollVelocity(
                            edgeY,
                            edgeHeight,
                            TerminalGlSelectionTouch.AUTO_SCROLL_EDGE_DP * density,
                        )
                    passing =
                        if (velocity == 0f) 0f else passing + abs(velocity) * EDGE_SCROLL_MS / 1000f
                    val whole = passing.toInt()
                    if (whole == 0) continue
                    passing -= whole
                    val currentHistory = edgeHistory ?: break
                    val before = currentHistory.scrollbackPosition
                    currentHistory.scrollBy(whole * sign(velocity).toInt())
                    if (currentHistory.scrollbackPosition == before) continue
                    // A scroll under a held finger is the user's, as a fling is, so the 120 Hz
                    // boost holds.
                    TerminalFrameRateBoost.markInteraction()
                    edgeScrolled = true
                    edgeAgain()
                    schedule()
                }
            }
    }

    /**
     * Ends the loupe and the edge scrolling when the selecting finger lifts or the selection goes.
     * Returns whether the history scrolled.
     */
    private fun endFollow(): Boolean {
        gl.endMagnify()
        edgeScroll?.cancel()
        edgeScroll = null
        edgeAgain = {}
        edgeHistory = null
        return edgeScrolled.also { edgeScrolled = false }
    }

    /**
     * Applies a selection step, from a long press or a double tap as in termlib's Terminal, on the
     * focused tile.
     */
    fun select(tile: TileTouchTarget, step: TileSelectStep, touchTime: Long, fingerTouch: Boolean) {
        when (step) {
            is TileSelectStep.Start -> {
                clearSelection()
                selected = PaneKey(tile.tileId, step.pane)
                TerminalDiagnostics.breadcrumb(
                    TerminalBreadcrumb.SELECTION_START,
                    arg0 = if (step.word) 1 else 0,
                    entityId = tile.tileId,
                )
                val programs = tile.controller.programs
                selectionPlugin = { programs.plugin(step.pane) }
                val pane = tile.panes.getValue(step.pane)
                pane.terminal.selection.start(step.row, step.column, step.word, touchTime)
                longPress()
                follow(pane, step.x, step.y, step.row, step.column) {
                    pane.terminal.selection.extend(step.row, step.column)
                }
            }
            is TileSelectStep.Extend -> {
                // Nothing extends once the selection under the finger has gone, as when output
                // switches screens or the pane's input ends.
                if (selected != PaneKey(tile.tileId, step.pane)) return
                val pane = tile.panes.getValue(step.pane)
                pane.terminal.selection.extend(step.row, step.column, touchTime)
                follow(pane, step.x, step.y, step.row, step.column) {
                    pane.terminal.selection.extend(step.row, step.column)
                }
            }
            // A still finger's lift undoes its wobble, unless the history scrolled under it.
            TileSelectStep.End -> {
                val scrolled = endFollow()
                selectedTerminal()?.selection?.run {
                    if (!scrolled && fingerTouch) settle(touchTime)
                    finish()
                }
            }
        }
        schedule()
    }
}
