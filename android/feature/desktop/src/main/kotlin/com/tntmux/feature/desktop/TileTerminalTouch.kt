package com.tntmux.feature.desktop

import com.tntmux.core.input.TerminalGesture
import com.tntmux.core.input.TerminalGestureAction
import com.tntmux.core.input.TerminalTouch
import com.tntmux.core.workspace.run
import com.tntmux.terminal.gl.TerminalGlEdgeReach
import kotlin.math.abs
import kotlin.math.hypot

/**
 * A pane of the focused tile that a touch can work: its place on the desktop in pixels, its cells,
 * and how much of it shows within its tile ([width] by [height]). [mouse] is true when one finger
 * is the program's mouse there, which happens on the focused pane, at its live screen, while its
 * program tracks the mouse.
 */
internal data class TilePane(
    val id: ULong,
    val left: Float,
    val top: Float,
    val cellWidth: Float,
    val cellHeight: Float,
    val columns: Int,
    val rows: Int,
    val mouse: Boolean,
    val width: Float = columns * cellWidth,
    val height: Float = rows * cellHeight,
) {
    fun holds(x: Float, y: Float) =
        x >= left && x < left + columns * cellWidth && y >= top && y < top + rows * cellHeight

    fun column(x: Float) =
        if (columns <= 0 || cellWidth <= 0f) 0
        else ((x - left) / cellWidth).toInt().coerceIn(0, columns - 1)

    fun row(y: Float) =
        if (rows <= 0 || cellHeight <= 0f) 0
        else ((y - top) / cellHeight).toInt().coerceIn(0, rows - 1)
}

/**
 * A step of a one-finger touch that works the program's mouse ([ApplicationPointer]), at cells of
 * its pane.
 */
internal sealed interface TileMouseStep {
    /** The first finger, which makes the touch the program's, at ([column], [row]) of [pane]. */
    data class Start(val pane: ULong, val column: Int, val row: Int) : TileMouseStep

    data object Click : TileMouseStep

    /**
     * A mouse drag to ([column], [row]). When initiated by a long-press [hold] ([held] is true),
     * [x] and [y] are the finger's pane-relative pixels for the magnifier loupe, and [started] is
     * true on the initial hold event.
     */
    data class Drag(
        val column: Int,
        val row: Int,
        val held: Boolean = false,
        val started: Boolean = false,
        val x: Float = 0f,
        val y: Float = 0f,
    ) : TileMouseStep

    data class Wheel(val pixels: Float) : TileMouseStep

    data object Cancel : TileMouseStep
}

/**
 * A step of a selection on a pane. A selection starts at a cell ([Start]): the character under a
 * long press, or the word under a double tap's second tap ([Start.word]). Its finger extends it to
 * other cells ([Extend]), and the finger's lift or the touch's end finishes it ([End]). Each start
 * and extension gives the finger's place in the pane (x, y). The loupe shows there, and near the
 * pane's top or bottom, the history scrolls under the finger.
 */
internal sealed interface TileSelectStep {
    data class Start(
        val pane: ULong,
        val column: Int,
        val row: Int,
        val word: Boolean,
        val x: Float,
        val y: Float,
    ) : TileSelectStep

    data class Extend(val pane: ULong, val column: Int, val row: Int, val x: Float, val y: Float) :
        TileSelectStep

    data object End : TileSelectStep
}

/** A cell of a tile's pane, at [column] of [row] among the rows the pane shows. */
internal data class TileCell(val pane: ULong, val column: Int, val row: Int)

/**
 * The work that one event does in a tile's terminal:
 * - [scroll] scrolls a pane's history by pixels.
 * - [pinch] lists steps of a pinch on the window's grid, each a scale and a phase: 0 starts, 1
 *   moves, 2 commits, and 3 cancels.
 * - [swipe] moves the fullscreen strip, with its travel and a phase: 0 claims, 1 drags, 2 releases,
 *   and 3 cancels. For a release, the caller replaces the travel with the fingers' speed.
 * - [fling] flings a pane's history at the finger's velocity.
 * - [tap] taps a pane, which focuses it.
 * - [mouse] is a step of the program's mouse.
 * - [stop] stops a fling under way, when a touch comes down or two fingers take the touch.
 * - [select] is a step of a selection.
 * - [at] is the cell where a tap's or a mouse click's finger came down. A link there takes the tap
 *   or the click.
 */
internal data class TileTouchStep(
    val scroll: Pair<ULong, Float>? = null,
    val pinch: List<Pair<Float, Int>> = emptyList(),
    val swipe: Pair<Float, Int>? = null,
    val fling: ULong? = null,
    val tap: ULong? = null,
    val mouse: TileMouseStep? = null,
    val stop: Boolean = false,
    val select: TileSelectStep? = null,
    val at: TileCell? = null,
)

/**
 * One touch sequence on the focused tile's terminal, from the first finger down to the last up:
 * - Two fingers work the window through [TerminalGesture], even over a pane whose program tracks
 *   the mouse. They scroll the history of the pane that both came down on, pinch the window's grid,
 *   or, with [swipes] in fullscreen, swipe the strip horizontally. A third finger or a lift drains
 *   the touch, and a lift settles a swipe. While a selection is under way, a second finger waits.
 * - One finger on a pane whose program tracks the mouse works that program's mouse. A tap clicks, a
 *   vertical drag past the slop turns the wheel, any other drag drags, and a held finger presses
 *   and drags.
 * - Otherwise, one finger past the slop scrolls its pane's history and flings it on release, and a
 *   tap focuses the pane. A held finger selects from the character under it, and with [doubleTap],
 *   the second tap selects from the word under it. Either selection extends as the finger moves.
 *   Within [inset] of a pane's edges, the finger reaches the pane's outermost cells from any
 *   starting point. Over the pane that shows a selection ([selectedPane]), a held finger selects
 *   nothing: it stays a tap, which clears the selection, or a scroll.
 *
 * One finger's scrolling and selection follow termlib's Terminal. Each touch waits
 * [SECOND_TOUCH_MILLIS] for a second finger before it acts on a move. Times are the events' times.
 */
internal class TileTerminalTouch(
    private val panes: List<TilePane>,
    private val slop: Float,
    private val holdMillis: Long,
    private val swipes: Boolean = false,
    private val doubleTap: Boolean = false,
    private val selectedPane: ULong? = null,
    private val inset: Float = 0f,
) {
    private var first: DesktopPointer? = null
    private var downTime = 0L
    private var pane: TilePane? = null
    private var last: DesktopPointer? = null
    private var mouse = false
    private var scrolling = false
    private var dragging = false
    private var held = false
    // Whether the first finger extends a selection, which a hold or a double tap starts, and how
    // the finger reaches
    // its pane's edges.
    private var selecting = false
    private var reach: TerminalGlEdgeReach? = null
    private var gesture: TerminalGesture? = null
    private var pinching = false
    // A claimed swipe follows each event's average finger movement, so the strip moves the terminal
    // under the fingers.
    private var swiping = false
    private var swipeX = 0f
    private var previous = emptyMap<Long, DesktopPointer>()
    // Set once the touch stops acting: after a third finger, a lift, a system cancel, or the
    // desktop taking the touch.
    private var drained = false

    /**
     * Returns the work of an event at [time]. [pressed] lists the fingers still down, which is none
     * once the last lifts or when [cancelled]. [cancelled] is true when the system cancels the
     * touch.
     */
    fun observe(
        pressed: List<DesktopPointer>,
        time: Long,
        cancelled: Boolean = false,
    ): TileTouchStep {
        val lead = first
        if (lead == null) {
            val down = pressed.firstOrNull() ?: return TileTouchStep()
            first = down
            last = down
            downTime = time
            val at = panes.firstOrNull { it.holds(down.x, down.y) }
            pane = at
            // The program's mouse takes the finger before a selection can, so a double tap there
            // clicks twice.
            mouse = at?.mouse == true
            selecting = at != null && doubleTap && !mouse
            val start = at?.takeIf { selecting }?.let { selectStart(it, down, word = true) }
            return TileTouchStep(
                stop = true,
                mouse =
                    at?.takeIf { mouse }
                        ?.let { TileMouseStep.Start(it.id, it.column(down.x), it.row(down.y)) },
                select = start,
            )
        }
        if (cancelled) return drain()
        if (drained) return TileTouchStep()
        // A third finger belongs to the desktop, and it cancels a pinch. A lift commits a pinch
        // instead.
        if (pressed.size > 2) return drain()
        if (!selecting && (gesture != null || pressed.size == 2)) return twoFingers(pressed, lead)
        val finger = pressed.firstOrNull { it.id == lead.id }
        val previous = last
        if (finger == null) return lifted(pressed.isEmpty())
        last = finger
        // The selection follows its finger within the pane it began on, and other fingers wait.
        if (selecting) {
            val p = pane!!
            val (column, row) = selectAt(p, finger)
            return TileTouchStep(
                select =
                    TileSelectStep.Extend(p.id, column, row, finger.x - p.left, finger.y - p.top),
            )
        }
        val dx = finger.x - lead.x
        val dy = finger.y - lead.y
        val decided = scrolling || dragging || held
        val graced = !decided && time - downTime <= SECOND_TOUCH_MILLIS
        val p = pane
        if (mouse) {
            // The finger came down on a pane whose program tracks the mouse.
            p!!
            return when {
                dragging ->
                    if (held) {
                        val (column, row) = selectAt(p, finger)
                        TileTouchStep(
                            mouse =
                                TileMouseStep.Drag(
                                    column,
                                    row,
                                    held = true,
                                    started = false,
                                    x = finger.x - p.left,
                                    y = finger.y - p.top,
                                ),
                        )
                    } else {
                        TileTouchStep(
                            mouse = TileMouseStep.Drag(p.column(finger.x), p.row(finger.y)),
                        )
                    }
                scrolling -> TileTouchStep(mouse = TileMouseStep.Wheel(finger.y - previous!!.y))
                graced || hypot(dx, dy) <= slop -> TileTouchStep()
                abs(dy) > abs(dx) ->
                    TileTouchStep(mouse = TileMouseStep.Wheel(dy)).also { scrolling = true }
                else ->
                    TileTouchStep(mouse = TileMouseStep.Drag(p.column(finger.x), p.row(finger.y)))
                        .also { dragging = true }
            }
        }
        if (scrolling) return TileTouchStep(scroll = p?.let { it.id to finger.y - previous!!.y })
        // Past the slop, scrolling starts from where the finger is, without the slop's movement, as
        // termlib's
        // initialScrollOffset does.
        if (!held && !graced && hypot(dx, dy) > slop) scrolling = true
        return TileTouchStep()
    }

    /**
     * Returns the work of the first finger held still past the long-press timeout ([holdMillis]) at
     * [time]. On a pane whose program tracks the mouse, the finger presses and drags. Otherwise it
     * selects from the character under it, as termlib's long press does, and the selection extends
     * as the finger moves.
     */
    fun hold(time: Long): TileTouchStep {
        if (
            first == null ||
                drained ||
                gesture != null ||
                scrolling ||
                dragging ||
                held ||
                selecting ||
                time - downTime < holdMillis
        ) {
            return TileTouchStep()
        }
        // Over a pane that shows a selection, a hold starts no new one, as termlib's long press
        // starts one only while
        // none is active. The finger stays a tap, which clears the selection, or a scroll.
        if (!mouse && selectedPane != null && pane?.id == selectedPane) return TileTouchStep()
        held = true
        val p = pane ?: return TileTouchStep()
        if (!mouse) {
            selecting = true
            return TileTouchStep(select = selectStart(p, last!!, word = false))
        }
        dragging = true
        val at = last!!
        val (column, row) = selectAt(p, at)
        return TileTouchStep(
            mouse =
                TileMouseStep.Drag(
                    column,
                    row,
                    held = true,
                    started = true,
                    x = at.x - p.left,
                    y = at.y - p.top,
                ),
        )
    }

    /**
     * Drains the touch when the desktop takes it, with three fingers or fingers on other tiles, or
     * when the touch is cancelled. A pinch or a swipe cancels, the program's mouse lets go, and a
     * selection ends.
     */
    fun drain(): TileTouchStep {
        if (drained) return TileTouchStep()
        drained = true
        val pinch = if (pinching) listOf(1f to 3) else emptyList()
        val swipe = (0f to 3).takeIf { swiping }
        pinching = false
        swiping = false
        return TileTouchStep(
            pinch = pinch,
            swipe = swipe,
            mouse = TileMouseStep.Cancel.takeIf { mouse },
            select = TileSelectStep.End.takeIf { selecting },
        )
    }

    /**
     * Returns the work of the first finger's lift: a release when [all] fingers are up, else the
     * end of its work.
     */
    private fun lifted(all: Boolean): TileTouchStep {
        drained = true
        val p = pane ?: return TileTouchStep()
        if (selecting) return TileTouchStep(select = TileSelectStep.End)
        val at = first!!.let { TileCell(p.id, p.column(it.x), p.row(it.y)) }
        if (mouse)
            return if (all && !scrolling && !dragging)
                TileTouchStep(mouse = TileMouseStep.Click, at = at)
            else TileTouchStep(mouse = TileMouseStep.Cancel)
        return when {
            !all -> TileTouchStep()
            scrolling -> TileTouchStep(fling = p.id)
            else -> TileTouchStep(tap = p.id, at = at)
        }
    }

    /**
     * Returns the work of two fingers through [TerminalGesture], from the first event with both
     * fingers down.
     */
    private fun twoFingers(pressed: List<DesktopPointer>, lead: DesktopPointer): TileTouchStep {
        val captured = gesture == null
        val g =
            gesture
                ?: run {
                    // The first finger is one of the two, because its lift drains the touch. It
                    // keeps the pane it came down on.
                    val a = pressed.firstOrNull { it.id == lead.id } ?: return drain()
                    val b = pressed.firstOrNull { it.id != lead.id } ?: return drain()
                    TerminalGesture(
                            TerminalTouch(a.id, a.x, a.y, pane?.id),
                            touchOf(b),
                            slop,
                            swipes,
                        )
                        .also { gesture = it }
                }
        // Capturing the touch ends the one-finger gesture: no fling or tap follows, and the
        // program's mouse lets go. It also stops a fling under way.
        val release = TileMouseStep.Cancel.takeIf { captured && mouse }
        if (captured) {
            mouse = false
            scrolling = false
        }
        val step =
            when (g.observe(pressed.map { TerminalTouch(it.id, it.x, it.y, null) })) {
                // TerminalGesture scrolls only the pane both fingers came down on.
                TerminalGestureAction.SCROLL ->
                    TileTouchStep(scroll = g.scrollPane!! to g.scrollPixels)
                TerminalGestureAction.PINCH ->
                    if (pinching) TileTouchStep(pinch = listOf(g.scale to 1))
                    else {
                        pinching = true
                        TileTouchStep(pinch = listOf(1f to 0, g.scale to 1))
                    }
                TerminalGestureAction.SWIPE -> {
                    swipeX =
                        if (swiping)
                            swipeX +
                                pressed
                                    .map { it.x - previous.getValue(it.id).x }
                                    .average()
                                    .toFloat()
                        else g.swipeX
                    TileTouchStep(swipe = swipeX to if (swiping) 1 else 0).also { swiping = true }
                }
                TerminalGestureAction.DRAINING -> {
                    drained = true
                    // A lift settles a swipe, and a third finger or a replacement finger cancels
                    // it.
                    TileTouchStep(
                            pinch = if (pinching) listOf(g.scale to 2) else emptyList(),
                            swipe = (0f to if (g.swipeSettles) 2 else 3).takeIf { swiping },
                        )
                        .also {
                            pinching = false
                            swiping = false
                        }
                }
                else -> TileTouchStep()
            }
        previous = pressed.associateBy { it.id }
        return step.copy(mouse = release, stop = captured)
    }

    private fun selectStart(p: TilePane, at: DesktopPointer, word: Boolean): TileSelectStep.Start {
        val (column, row) = selectAt(p, at)
        return TileSelectStep.Start(p.id, column, row, word, at.x - p.left, at.y - p.top)
    }

    /**
     * Returns the cell that a selecting finger works in [p], as termlib's selectionPoint does. Near
     * a shown edge, it's the outermost cell there.
     */
    private fun selectAt(p: TilePane, at: DesktopPointer): Pair<Int, Int> {
        val r =
            reach
                ?: TerminalGlEdgeReach(
                        minOf(p.width, p.columns * p.cellWidth),
                        minOf(p.height, p.rows * p.cellHeight),
                        inset,
                    )
                    .also { reach = it }
        val (x, y) = r.position(at.x - p.left, at.y - p.top)
        return p.column(p.left + x) to p.row(p.top + y)
    }

    private fun touchOf(p: DesktopPointer) =
        TerminalTouch(p.id, p.x, p.y, panes.firstOrNull { it.holds(p.x, p.y) }?.id)

    companion object {
        /**
         * How long one finger's move waits for a second finger, as termlib's
         * WAIT_FOR_SECOND_TOUCH_MS.
         */
        const val SECOND_TOUCH_MILLIS = 40L
    }
}
