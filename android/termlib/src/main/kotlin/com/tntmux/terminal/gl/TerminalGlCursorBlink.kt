package com.tntmux.terminal.gl

/**
 * The GL renderer's cursor blink, as a state machine. A visible cursor shows. A blinking cursor (in
 * the focused pane, with the keyboard enabled, the window focused, and the display started) toggles
 * every [PERIOD_MS] for [TOGGLES] periods after each snapshot, and then holds solid.
 */
class TerminalGlCursorBlink {
    /** Whether the cursor shows now. */
    var shown = true
        private set

    /**
     * Whether [tick] should run every [PERIOD_MS]: the cursor is visible, blinking, and not yet
     * holding solid.
     */
    val running: Boolean
        get() = visible && blinks && ticks < TOGGLES

    private var visible = false
    private var blinks = false
    private var sequence = Long.MIN_VALUE
    private var ticks = 0

    /**
     * A snapshot or a change of focus: true when the blink starts again from its first period (a
     * blinking cursor does with each snapshot), so its ticks restart. Either way it may have
     * stopped ([running]) and the cursor shows or hides ([shown]).
     */
    fun observe(visible: Boolean, blinks: Boolean, sequence: Long): Boolean {
        val key = if (blinks) sequence else 0L
        if (visible == this.visible && blinks == this.blinks && key == this.sequence) return false
        this.visible = visible
        this.blinks = blinks
        this.sequence = key
        ticks = 0
        shown = visible
        return running
    }

    /** A period passed: the cursor toggles, and holds solid once the last toggle has passed. */
    fun tick() {
        ticks++
        shown = if (ticks < TOGGLES) !shown else true
    }

    /**
     * Forgets everything observed, as when the GL surface goes: the next [observe] starts afresh.
     */
    fun reset() {
        visible = false
        blinks = false
        sequence = Long.MIN_VALUE
        ticks = 0
        shown = true
    }

    companion object {
        const val PERIOD_MS = 500L
        const val TOGGLES = 30
    }
}
