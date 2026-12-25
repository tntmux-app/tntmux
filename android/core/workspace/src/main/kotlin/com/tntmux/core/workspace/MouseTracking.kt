package com.tntmux.core.workspace

import com.tntmux.core.input.TerminalMouseMode
import com.tntmux.core.input.TerminalMouseTracking
import com.tntmux.ffi.MouseMode
import com.tntmux.ffi.MouseTracking

fun MouseMode?.toTerminalMouseMode(): TerminalMouseMode {
    val mode = this ?: return TerminalMouseMode()
    val tracking =
        when (mode.tracking) {
            MouseTracking.OFF -> TerminalMouseTracking.OFF
            MouseTracking.PRESS -> TerminalMouseTracking.PRESS
            MouseTracking.DRAG -> TerminalMouseTracking.DRAG
            MouseTracking.MOTION -> TerminalMouseTracking.MOTION
        }
    return TerminalMouseMode(tracking, mode.sgr, mode.utf8)
}
