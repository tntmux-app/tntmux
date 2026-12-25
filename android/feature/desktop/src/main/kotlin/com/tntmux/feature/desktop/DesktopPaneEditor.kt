package com.tntmux.feature.desktop

import android.view.MotionEvent
import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalWindowFrame
import com.tntmux.terminal.gl.TerminalGlChromeItem
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow

/**
 * The height of a pane edit's button row above its terminal, and how far from a divider a finger
 * takes it.
 */
private const val PANE_EDIT_ROW_DP = 48
private const val PANE_DIVIDER_REACH_DP = 24

/** Owns the focused tile's pane edit, including its preview, touches, and popup controls. */
internal class DesktopPaneEditor(
    private val chrome: DesktopChromePainter,
    private val popups: DesktopPopups,
    private val density: Float,
    private val slop: Float,
    private val schedule: () -> Unit,
) {
    // The focused tile's controller, whose panes the drawer's Resize panes and Rearrange panes
    // edit.
    private var editTarget: TerminalController? = null
    // The focused tile's pane edit, which resizes dividers or swaps panes. paneEdit is the edited
    // tile's controller and
    // the state the edit began under; any change to that state ends the edit. dividerPick is the
    // picked divider (on a
    // new layout, its first available one), dividerPreview is a divider drag's preview, and
    // swapPick is the panes
    // picked for a swap. editArea is where the edited terminal lay, and editTouch is the touch
    // editing it.
    private var paneEdit: Pair<TerminalController, List<Any?>>? = null
    private var dividerPick: Pair<String, UInt?>? = null
    private var dividerPreview: Pair<UInt, Int>? = null
    private var swapPick: Pair<ULong?, ULong?> = null to null
    private var editArea: EditArea? = null
    private var editTouch: PaneEditTouch? = null
    // The height of the pane edit's row of buttons, as Compose laid it out.
    private var paneEditRow = 0

    val active: TerminalController?
        get() = paneEdit?.first

    val rowHeight: Int
        get() = maxOf(paneEditRow, (PANE_EDIT_ROW_DP * density).roundToInt())

    private var shownEdit: EditArea? = null
    private var shownEditBar: PaneEditBarAt? = null
    var overlay: Pair<String, List<TerminalGlChromeItem>>? = null
        private set

    // The pane edit's buttons act on the edited tile as it last showed.
    val buttons =
        DesktopPaneEdits(
            selectDivider = { id -> editing { dividerPick = it.frame.layoutToken to id } },
            resizeDivider = { id, cells ->
                editing { it.controller.resizeDivider(it.frame, id, cells) }
            },
            chooseSwap = { source, destination ->
                swapPick = source to destination
                schedule()
            },
            swap = { source, destination ->
                editing {
                    swapPick = null to null
                    it.controller.swapPanes(it.frame, source, destination)
                }
            },
            rowHeight = { height ->
                paneEditRow = height
                schedule()
            },
        )

    fun update(
        focusedController: TerminalController?,
        layout: DesktopLayout,
        holder: DesktopStateHolder,
        exiting: Boolean,
    ) {
        shownEdit = null
        shownEditBar = null
        overlay = null
        // A pane edit ends when its tile loses focus, or when the camera, fullscreen, the tiles, a
        // tile's move or resize, the desktop's width, or an exit changes. The desktop's height
        // doesn't end it, since the keyboard changes the height. The controller ends its own edit
        // on a new connection.
        val editKey =
            listOf(
                layout.camera,
                layout.fullscreen,
                layout.tiles.map { it.tile.bounds },
                holder.dragged.toSet(),
                holder.previewed.toSet(),
                layout.width,
                exiting,
            )
        paneEdit?.let { (controller, key) ->
            if (
                controller !== focusedController ||
                    key != editKey ||
                    controller.paneEditMode.value == PaneEditMode.NONE
            ) {
                controller.setPaneEditMode(PaneEditMode.NONE)
                paneEdit = null
            }
        }
        if (
            paneEdit == null &&
                focusedController?.paneEditMode?.value?.let { it != PaneEditMode.NONE } == true
        ) {
            paneEdit = focusedController to editKey
        }
        editTarget = focusedController
    }

    fun draw(shown: TileScene, controller: TerminalController?, flows: MutableList<Flow<*>>) {
        val id = shown.tile.tile.id
        val frame = shown.frame
        val placed = shown.panes
        if (shown.editing && frame != null && placed != null) {
            // A frame shows only with a controller, so the controller isn't null here.
            flows += controller!!.paneTitles
            val content = shown.content
            val area =
                EditArea(
                    id,
                    controller,
                    frame,
                    controller.paneEditMode.value,
                    controller.paneEditUpdate.value.pending,
                    content.left.toFloat(),
                    content.top.toFloat(),
                    placed.cellWidth,
                    placed.cellHeight,
                    content.width,
                    content.height,
                )
            val (bar, items) = showPaneEdit(area, shown.row)
            shownEdit = area
            shownEditBar = bar
            overlay = id to items
        }
    }

    fun place() {
        // A pane edit's buttons and touches follow its tile as it shows.
        editArea = shownEdit
        if (shownEdit == null) editTouch = null
        popups.paneEdit = shownEditBar.takeUnless { popups.covering }
    }

    fun end() {
        active?.setPaneEditMode(PaneEditMode.NONE)
    }

    fun hide() {
        end()
        paneEdit = null
        editArea = null
        editTouch = null
        popups.paneEdit = null
        shownEdit = null
        shownEditBar = null
        overlay = null
    }

    fun endTouch() {
        // A pane edit's drag ends too, with its preview, as when a new touch starts or an edge
        // takes this one.
        editTouch = null
        dividerPreview = null
    }

    /**
     * Starts [mode] on the focused tile, or ends its edit (the drawer's Resize panes or Done
     * resizing, Back, and the like).
     */
    fun toggle(mode: PaneEditMode) {
        val controller = editTarget ?: return
        controller.setPaneEditMode(
            if (controller.paneEditMode.value == mode) PaneEditMode.NONE else mode,
        )
    }

    /**
     * Runs a pane edit button's [action] on the edit as it last showed, which the row can outlive
     * by a frame.
     */
    private fun editing(action: (EditArea) -> Unit) {
        editArea?.let(action)
        schedule()
    }

    /**
     * Draws a pane edit on [area]'s tile: its buttons in the [row] above the terminal, and over the
     * terminal either each divider or the picked panes' outlines. A divider is gray when it can't
     * move, yellow when picked, and cyan otherwise, and a drag's preview moves it by whole cells.
     * The swap's source is outlined in cyan and its destination in yellow. Returns where the button
     * row goes and the chrome to draw.
     */
    private fun showPaneEdit(
        area: EditArea,
        row: Int,
    ): Pair<PaneEditBarAt, List<TerminalGlChromeItem>> {
        // A new layout, mode, pending state, or cell size ends a drag and clears the picks.
        if (editArea?.key != area.key) {
            editTouch = null
            dividerPreview = null
            swapPick = null to null
        }
        val frame = area.frame
        val picked =
            dividerPick?.takeIf { it.first == frame.layoutToken }?.second
                ?: frame.dividers
                    .firstOrNull { it.available }
                    ?.id
                    .also { dividerPick = frame.layoutToken to it }
        val (source, destination) = swapPick
        val clip = PixelRect(area.left.toInt(), area.top.toInt(), area.width, area.height)
        val (cw, ch) = area.cellWidth to area.cellHeight
        val out = ArrayList<TerminalGlChromeItem>()
        if (area.mode == PaneEditMode.RESIZE)
            for (d in frame.dividers) {
                val delta = dividerPreview?.takeIf { it.first == d.id }?.second ?: 0
                val x = area.left + (d.x.toInt() + if (d.vertical) .5f + delta else 0f) * cw
                val y = area.top + (d.y.toInt() + if (d.vertical) 0f else .5f + delta) * ch
                val color =
                    if (!d.available) DesktopColors.GRAY
                    else if (d.id == picked) DesktopColors.YELLOW else DesktopColors.CYAN
                out +=
                    chrome.divider(
                        x,
                        y,
                        d.length.toInt() * if (d.vertical) ch else cw,
                        d.vertical,
                        color,
                        clip,
                    )
            }
        else
            for (pane in frame.panes) {
                val p = pane.snapshot
                if (p.id != source && p.id != destination) continue
                out +=
                    chrome.outline(
                        area.left + p.x.toInt() * cw,
                        area.top + p.y.toInt() * ch,
                        area.left + (p.x.toInt() + p.width.toInt()) * cw,
                        area.top + (p.y.toInt() + p.height.toInt()) * ch,
                        if (p.id == source) DesktopColors.CYAN else DesktopColors.YELLOW,
                        clip,
                    )
            }
        return PaneEditBarAt(
            area.tileId,
            area.left.toInt(),
            area.top.toInt() - row,
            area.width,
            area.mode,
            frame,
            picked,
            source,
            destination,
            area.pending,
            area.controller.paneTitles.value,
        ) to out
    }

    /**
     * Handles a touch on the focused tile's terminal while its panes are edited: a divider's drag,
     * or a drag from pane to pane, unless an edit is pending. The desktop taking the touch cancels
     * it.
     */
    fun touch(
        event: MotionEvent,
        step: DesktopTouchStep,
        pressed: List<DesktopPointer>,
        cancelled: Boolean,
        hitTest: (DesktopPointer) -> DesktopHit,
    ) {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val area = editArea?.takeUnless { it.pending } ?: return
            val hit = hitTest(pressed.first())
            if (
                step.decision.mode != DesktopGestureMode.TERMINAL ||
                    hit.target != DesktopTarget(area.tileId) ||
                    hit.covering
            )
                return
            editTouch =
                PaneEditTouch(
                    area.mode,
                    area.frame,
                    area.left,
                    area.top,
                    area.cellWidth,
                    area.cellHeight,
                    area.width,
                    area.height,
                    PANE_DIVIDER_REACH_DP * density,
                    slop,
                )
        }
        val touch = editTouch ?: return
        // The edit area exists while its touch lasts, since the touch ends when the tile's edit
        // stops showing.
        val area = editArea!!
        val result =
            if (step.decision.mode == DesktopGestureMode.TERMINAL) touch.observe(pressed, cancelled)
            else touch.drain()
        result.select?.let { dividerPick = area.frame.layoutToken to it }
        result.preview?.let { dividerPreview = it }
        if (result.previewEnds) dividerPreview = null
        result.resize?.let { (id, cells) -> area.controller.resizeDivider(area.frame, id, cells) }
        result.choose?.let { swapPick = it }
        result.swap?.let { (source, destination) ->
            area.controller.swapPanes(area.frame, source, destination)
        }
        if (step.ended) editTouch = null
        schedule()
    }

    /**
     * A pane edit's tile as it shows: its terminal's grid at ([left], [top]), the grid's cell size,
     * and the terminal area, [width] by [height] pixels.
     */
    private data class EditArea(
        val tileId: String,
        val controller: TerminalController,
        val frame: TerminalWindowFrame,
        val mode: PaneEditMode,
        val pending: Boolean,
        val left: Float,
        val top: Float,
        val cellWidth: Float,
        val cellHeight: Float,
        val width: Int,
        val height: Int,
    ) {
        /**
         * What a drag, its preview, and the picks belong to. A change in any of these ends them.
         */
        val key
            get() = listOf(frame.id, frame.layoutToken, mode, pending, cellWidth, cellHeight)
    }
}
