package com.tntmux.feature.desktop

import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.OverScroller
import com.tntmux.core.input.ApplicationPointer
import com.tntmux.core.input.TerminalScrollRows
import com.tntmux.core.input.encodeMouseRelease
import com.tntmux.terminal.gl.TerminalGlDesktopTerminal
import com.tntmux.terminal.gl.TerminalGlDesktopView
import com.tntmux.terminal.gl.TerminalGlSelectionTouch
import com.tntmux.terminal.termlib.TerminalFrameRateBoost
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The shortest double tap, as in Compose: a second down sooner is a bounce. */
internal const val DOUBLE_TAP_MIN_MILLIS = 40L

/** Runs the focused tile's terminal gestures and drains them when their target changes. */
internal class DesktopTerminalTouch(
    private val gl: TerminalGlDesktopView,
    private val slop: Float,
    private val selection: DesktopSelection,
    private val paneEditor: DesktopPaneEditor,
    private val scope: () -> CoroutineScope,
    private val swipesAllowed: (String) -> Boolean,
    private val strip: () -> FullscreenStrip?,
    private val pinch: (TerminalTouchAct.Pinch) -> Unit,
    private val onTerminalClaim: () -> Unit,
    private val showLink: (String) -> Unit,
    private val longPress: () -> Unit,
    private val desktopHeight: () -> Int,
    private val schedule: () -> Unit,
    private val postOnAnimation: (Runnable) -> Unit,
) {
    private val density = gl.resources.displayMetrics.density
    // The focused tile's terminal as it shows, for touches on it.
    var target: TileTouchTarget? = null
        private set

    /**
     * One-shot bypass of mouse tracking for native text selection on a tile (from the tile menu's
     * Select text action). Cleared when selection clears, focus leaves the tile, or the desktop
     * hides.
     */
    var bypassMouseTile: String? = null

    // These hold a touch on the focused tile's terminal: the gesture, the tile where it began, the
    // fingers' velocity, each pane's history rows, the program's mouse, and the long press. `fling`
    // can outlive the touch.
    private var tileTouch: TileTerminalTouch? = null
    private var tileTouchOf: TileTouchTarget? = null
    private var velocity: VelocityTracker? = null
    private val historyRows = HashMap<ULong, TerminalScrollRows>()
    private var mouseRoute: ApplicationPointer? = null
    private var mousePane: PaneTouchTarget? = null
    private var mouseMagnifying = false
    private var tileHold: Job? = null
    private var fling: HistoryFling? = null
    // The touch's time (its event's, or a hold's), and whether a finger makes it. A stylus or a
    // mouse selects without
    // the finger's edge reach, handle travel, and lift filter, as in termlib (isFinger).
    private var touchTime = 0L
    private var fingerTouch = true
    private var lastTerminalTap: Triple<String, Long, DesktopPointer>? = null

    fun place(shownInTile: TileTouchTarget?) {
        val previousTile = target?.tileId
        target = shownInTile
        if (
            bypassMouseTile != null &&
                shownInTile?.tileId != bypassMouseTile &&
                (previousTile == bypassMouseTile || shownInTile?.tileId != previousTile)
        ) {
            bypassMouseTile = null
        }
        // A touch on the terminal ends when its panes, cells, or input change, or the terminal
        // goes. A move alone
        // doesn't end it (TileTouchTarget.sameTerminal).
        tileTouchOf?.let { if (shownInTile?.sameTerminal(it) != true) endTouch() }
    }

    fun hide() {
        endTouch()
        bypassMouseTile = null
        fling = null
        target = null
    }

    /**
     * Handles a touch's part on the focused tile's terminal ([TileTerminalTouch]), as termlib's
     * Terminal takes touches. It runs from a first finger on the terminal while the tile is live,
     * and stops once the touch ends or the desktop takes it. While the terminal's input is off, the
     * touch only scrolls its history.
     */
    fun touch(
        event: MotionEvent,
        desktop: DesktopTouch,
        step: DesktopTouchStep,
        pressed: List<DesktopPointer>,
        cancelled: Boolean,
        fullscreen: String?,
        hitTest: (DesktopPointer) -> DesktopHit,
        first: DesktopPointer,
    ) {
        touchTime = event.eventTime
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            endTouch()
            fingerTouch = event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
            val tile = target ?: return
            // Only a touch on the terminal itself counts: one on a notice or a control over it
            // doesn't.
            val at = pressed.first()
            val hit = hitTest(at)
            if (
                step.decision.mode != DesktopGestureMode.TERMINAL ||
                    hit.target != DesktopTarget(tile.tileId) ||
                    hit.covering
            )
                return
            val hold = ViewConfiguration.getLongPressTimeout().toLong()
            // A tap soon after another and near it is a double tap. Unless the program takes the
            // mouse, it selects the word there.
            val last = lastTerminalTap
            lastTerminalTap = null
            val doubleTap =
                last != null &&
                    last.first == tile.tileId &&
                    event.downTime - last.second in
                        DOUBLE_TAP_MIN_MILLIS..ViewConfiguration.getDoubleTapTimeout() &&
                    hypot(at.x - last.third.x, at.y - last.third.y) <= slop
            val bypassMouse = bypassMouseTile == tile.tileId
            val startedTouch =
                TileTerminalTouch(
                    tile.panes.values.map { it.touchPane(tile, bypassMouse) },
                    slop,
                    hold,
                    swipes = fullscreen == tile.tileId && swipesAllowed(tile.tileId),
                    doubleTap = doubleTap,
                    selectedPane = selection.selected?.takeIf { it.tileId == tile.tileId }?.paneId,
                    inset =
                        if (fingerTouch) TerminalGlSelectionTouch.EDGE_INSET_DP * density else 0f,
                )
            tileTouch = startedTouch
            tileTouchOf = tile
            velocity = VelocityTracker.obtain()
            val down = event.downTime
            // An edge's claim, whose hold is shorter, ends this hold first. A held finger selects
            // or presses the program's mouse, and a tile that only scrolls does neither.
            if (tile.allowsLocalInspect)
                tileHold =
                    scope().launch {
                        delay(hold)
                        touchTime = down + hold
                        act(tile, startedTouch.hold(down + hold))
                    }
        }
        val touch =
            tileTouch
                ?: run {
                    // The terminal takes no touches, as when it isn't live. Two fingers on it are
                    // then the desktop's, as a pinch over a live one becomes, but not in fullscreen
                    // or over a pane edit, where a second finger cancels a drag.
                    if (
                        pressed.size >= 2 &&
                            step.decision.mode == DesktopGestureMode.TERMINAL &&
                            fullscreen == null &&
                            paneEditor.active == null
                    ) {
                        desktop.takeForDesktop()
                    }
                    return
                }
        val touchTile = tileTouchOf!!
        velocity!!.addMovement(event)
        if (step.decision.mode == DesktopGestureMode.TERMINAL) {
            val observed = touch.observe(pressed, event.eventTime, cancelled)
            // On the desktop, a pinch over the terminal moves the camera from the next event; text
            // size steps come from
            // the tile menu. In fullscreen, a pinch scales the tile's temporary text.
            if (fullscreen == null && observed.pinch.isNotEmpty()) desktop.takeForDesktop()
            // A two-finger swipe's release settles at the fingers' average speed, which is their
            // centroid's speed.
            val tapped =
                act(
                    touchTile,
                    if (observed.swipe?.second == 2) observed.copy(swipe = fingersSpeed(event) to 2)
                    else observed,
                )
            // A tap is kept for a double tap's second tap, unless it was held past a long press,
            // such as a hold over a
            // selection.
            if (
                tapped && event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()
            )
                lastTerminalTap = Triple(touchTile.tileId, event.eventTime, first)
        } else {
            endTouch()
        }
        if (step.ended) endTouch()
    }

    /** The fingers' average horizontal speed in [event], in pixels a second. */
    private fun fingersSpeed(event: MotionEvent): Float {
        val tracker = velocity!!
        tracker.computeCurrentVelocity(1000)
        return (0 until event.pointerCount)
            .map { tracker.getXVelocity(event.getPointerId(it)) }
            .average()
            .toFloat()
    }

    /**
     * Ends the terminal's part of the touch: anything still under way drains (a pinch cancels, the
     * mouse lets go).
     */
    fun endTouch() {
        tileHold?.cancel()
        tileHold = null
        paneEditor.endTouch()
        val activeTouch = tileTouch
        val activeTile = tileTouchOf
        tileTouch = null
        tileTouchOf = null
        if (activeTouch != null) act(activeTile!!, activeTouch.drain())
        velocity?.recycle()
        velocity = null
        historyRows.clear()
        mouseRoute = null
        mousePane = null
        endMouseMagnify()
    }

    /**
     * Applies one [TileTouchStep] on the [tile] where the touch began ([terminalTouchActs]).
     * Returns whether a tap acted.
     */
    private fun act(tile: TileTouchTarget, step: TileTouchStep): Boolean {
        var tapped = false
        val acts =
            terminalTouchActs(
                step,
                allowsRemoteInput = tile.allowsRemoteInput,
                allowsLocalInspect = tile.allowsLocalInspect,
                selectionShown = selection.selected != null,
            ) { at ->
                tile.panes.getValue(at.pane).terminal.linkAt(at.row, at.column)
            }
        for (act in acts) when (act) {
            TerminalTouchAct.StopFling -> fling = null
            is TerminalTouchAct.Scroll -> {
                val pane = tile.panes.getValue(act.pane)
                val history = pane.terminal.scrollController
                history.scrollBy(
                    historyRows
                        .getOrPut(act.pane) { TerminalScrollRows() }
                        .consume(
                            act.pixels,
                            pane.cellHeight,
                            history.scrollbackPosition,
                            history.maxScrollback,
                        ),
                )
                schedule()
            }
            is TerminalTouchAct.Pinch -> pinch(act)
            // A two-finger swipe drags fullscreen's strip, which is gone if fullscreen ended under
            // it, as a capture ends it.
            is TerminalTouchAct.Swipe -> strip()?.swipe(act.value, act.phase)
            is TerminalTouchAct.Fling -> {
                val pane = tile.panes.getValue(act.pane)
                val tracker = velocity!!
                tracker.computeCurrentVelocity(1000)
                HistoryFling(pane.terminal, pane.cellHeight, tracker.yVelocity)
                    .also { fling = it }
                    .run()
            }
            is TerminalTouchAct.Select -> {
                // A selection belongs to the terminal, so no edge or one-finger zoom takes it.
                if (act.step is TileSelectStep.Start) onTerminalClaim()
                selection.select(tile, act.step, touchTime, fingerTouch)
            }
            is TerminalTouchAct.ShowLink -> {
                showLink(act.url)
                mouseRoute?.cancel()
                mouseRoute = null
                mousePane = null
                endMouseMagnify()
            }
            TerminalTouchAct.ClearSelection -> {
                selection.clearSelection()
                tapped = true
            }
            is TerminalTouchAct.FocusPane -> {
                tile.controller.focusPane(act.pane)
                tapped = true
            }
            is TerminalTouchAct.Mouse -> mouse(tile, act.step)
        }
        if (
            step.tap != null &&
                tile.allowsLocalInspect &&
                acts.none { it is TerminalTouchAct.ShowLink }
        ) {
            tapped = true
        }
        return tapped
    }

    /** Routes one finger on the focused pane to the program's mouse ([ApplicationPointer]). */
    private fun mouse(tile: TileTouchTarget, step: TileMouseStep) {
        if (step is TileMouseStep.Start) {
            // The program's mouse ends the keyboard's composition, as an extra key does (Keyboard
            // suggestions).
            gl.endComposition()
            val pane = tile.panes.getValue(step.pane)
            mousePane = pane
            val engine = pane.engine
            val resource = engine.emulator.value ?: return
            val original = engine.mouseScrollState
            val controller = tile.controller
            // The route keeps its destination: a new emulator or mouse mode, or the focus leaving
            // the pane, drains it.
            val focus = tile.tileId to pane.id
            mouseRoute =
                ApplicationPointer(
                    original.mode,
                    step.column,
                    step.row,
                    pane.cellHeight,
                    valid = {
                        engine.emulator.value === resource &&
                            engine.mouseScrollState == original &&
                            focusOwner() == focus
                    },
                    send = { bytes, release ->
                        engine.dispatchMouseInput(resource, original, bytes) {
                            controller.dispatchMouseInput(pane.id, original.generation, it, release)
                        }
                    },
                    release = { x, y ->
                        val current = engine.mouseScrollState
                        if (current.generation == original.generation)
                            controller.dispatchMouseInput(
                                pane.id,
                                original.generation,
                                encodeMouseRelease(original.mode, current.mode, x, y),
                                true,
                            )
                    },
                )
            return
        }
        val route = mouseRoute ?: return
        when (step) {
            TileMouseStep.Click -> {
                endMouseMagnify()
                route.click()
            }
            is TileMouseStep.Drag -> {
                if (!route.drag(step.column, step.row)) {
                    endMouseMagnify()
                    return
                }
                if (step.held) {
                    if (step.started) {
                        onTerminalClaim()
                        longPress()
                    }
                    mousePane?.let { pane ->
                        mouseMagnifying = true
                        gl.magnify(
                            pane.left + (step.column + 0.5f) * pane.cellWidth,
                            pane.top + (step.row + 0.5f) * pane.cellHeight,
                            pane.left + step.x,
                            pane.top + step.y,
                            desktopHeight(),
                        )
                    }
                }
            }
            is TileMouseStep.Wheel -> {
                endMouseMagnify()
                route.scroll(step.pixels)
            }
            else -> {
                endMouseMagnify()
                route.cancel()
            }
        }
    }

    private fun endMouseMagnify() {
        if (!mouseMagnifying) return
        mouseMagnifying = false
        gl.endMagnify()
    }

    /** The tile and pane whose terminal takes touches now. */
    private fun focusOwner() = target?.let { it.tileId to it.focusedPane }

    /**
     * Flings a pane's history at [velocity] pixels a second, where down goes back, decaying as
     * termlib's scroll offset does (splineBasedDecay). It moves whole lines a frame until it rests,
     * the history moves another way (typing, output), or another touch stops it.
     */
    private inner class HistoryFling(
        private val terminal: TerminalGlDesktopTerminal,
        private val rowHeight: Float,
        velocity: Float,
    ) : Runnable {
        private val history = terminal.scrollController
        private val scroller = OverScroller(gl.context)
        // Measured from where the fling starts, so it starts without a jump. Its limits round
        // outward, so it reaches
        // live and the top.
        private val start = history.scrollbackPosition
        private var position = start

        init {
            scroller.fling(
                0,
                0,
                0,
                velocity.roundToInt(),
                0,
                0,
                -ceil(start * rowHeight).toInt(),
                ceil((history.maxScrollback - start) * rowHeight).toInt(),
            )
        }

        override fun run() {
            if (fling !== this) return
            // It ends at rest, when the history moves another way (typing, output) or when its
            // terminal goes.
            if (
                history.scrollbackPosition != position ||
                    terminal.released ||
                    !scroller.computeScrollOffset()
            ) {
                fling = null
                return
            }
            // A fling is interaction until it settles.
            TerminalFrameRateBoost.markInteraction()
            history.scrollBy(start + (scroller.currY / rowHeight).toInt() - position)
            position = history.scrollbackPosition
            // The pane's history notice follows.
            schedule()
            postOnAnimation(this)
        }
    }
}
