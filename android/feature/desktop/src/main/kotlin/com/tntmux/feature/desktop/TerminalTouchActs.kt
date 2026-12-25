package com.tntmux.feature.desktop

/** What a step of a touch on a tile's terminal does ([terminalTouchActs]). */
internal sealed interface TerminalTouchAct {
    /** Stops a fling under way. */
    data object StopFling : TerminalTouchAct

    /** Scrolls [pane]'s history by the [pixels] its fingers moved. */
    data class Scroll(val pane: ULong, val pixels: Float) : TerminalTouchAct

    /** Scales the fullscreen tile's text by a pinch's [scale], in its [phase]. */
    data class Pinch(val scale: Float, val phase: Int) : TerminalTouchAct

    /** Drags fullscreen's strip by a two-finger swipe's [value], in its [phase]. */
    data class Swipe(val value: Float, val phase: Int) : TerminalTouchAct

    /** Flings [pane]'s history at the finger's velocity as it lifts. */
    data class Fling(val pane: ULong) : TerminalTouchAct

    /** Starts, extends, or ends a selection. */
    data class Select(val step: TileSelectStep) : TerminalTouchAct

    /** Shows an OSC 8 link's [url] to open or copy, and lets go of the program's mouse. */
    data class ShowLink(val url: String) : TerminalTouchAct

    /** A tap clears the selection. */
    data object ClearSelection : TerminalTouchAct

    /** A tap focuses [pane]. */
    data class FocusPane(val pane: ULong) : TerminalTouchAct

    /** Passes the program's mouse its [step]. */
    data class Mouse(val step: TileMouseStep) : TerminalTouchAct
}

/**
 * Returns what [step] does on a tile's terminal, in the order the desktop applies it. When
 * [allowsLocalInspect] is false (while switching windows or refreshing), the tile takes only the
 * step's history parts. When [allowsLocalInspect] is true but [allowsRemoteInput] is false (a
 * dismissed disconnected stale frame), local gestures, selection, and OSC 8 links work while remote
 * pane focus and program mouse events stay off. A tap, or the program's click, on an OSC 8 link
 * (the link [linkAt] finds at the step's cell) shows the link instead, even when the program takes
 * the mouse. While a selection shows ([selectionShown]), a tap clears it instead, as in termlib's
 * Terminal. Without one, a tap focuses its pane when [allowsRemoteInput] is true.
 */
internal fun terminalTouchActs(
    step: TileTouchStep,
    allowsRemoteInput: Boolean,
    allowsLocalInspect: Boolean,
    selectionShown: Boolean,
    linkAt: (TileCell) -> String?,
): List<TerminalTouchAct> = buildList {
    if (step.stop) add(TerminalTouchAct.StopFling)
    step.scroll?.let { (pane, pixels) -> add(TerminalTouchAct.Scroll(pane, pixels)) }
    if (allowsLocalInspect) {
        for ((scale, phase) in step.pinch) add(TerminalTouchAct.Pinch(scale, phase))
        step.swipe?.let { (value, phase) -> add(TerminalTouchAct.Swipe(value, phase)) }
    }
    step.fling?.let { add(TerminalTouchAct.Fling(it)) }
    if (!allowsLocalInspect) return@buildList
    step.select?.let { add(TerminalTouchAct.Select(it)) }
    val link = step.at?.takeIf { step.tap == null || !selectionShown }?.let(linkAt)
    if (link != null) {
        add(TerminalTouchAct.ShowLink(link))
        return@buildList
    }
    step.tap?.let {
        if (selectionShown) add(TerminalTouchAct.ClearSelection)
        else if (allowsRemoteInput) add(TerminalTouchAct.FocusPane(it))
    }
    if (allowsRemoteInput) step.mouse?.let { add(TerminalTouchAct.Mouse(it)) }
}
