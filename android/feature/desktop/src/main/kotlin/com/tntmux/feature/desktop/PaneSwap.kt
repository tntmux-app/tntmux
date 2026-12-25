package com.tntmux.feature.desktop

import com.tntmux.core.workspace.TerminalWindowFrame

/** Same half-open cell rectangles as the renderer, restricted to the visible viewport. */
internal fun swapPaneAt(
    frame: TerminalWindowFrame,
    x: Float,
    y: Float,
    cellWidth: Float,
    cellHeight: Float,
    width: Int,
    height: Int,
): ULong? {
    if (x < 0 || y < 0 || x >= width || y >= height) return null
    return frame.panes
        .firstOrNull { pane ->
            val p = pane.snapshot
            p.visible &&
                x >= p.x.toInt() * cellWidth &&
                x < (p.x.toInt() + p.width.toInt()) * cellWidth &&
                y >= p.y.toInt() * cellHeight &&
                y < (p.y.toInt() + p.height.toInt()) * cellHeight
        }
        ?.snapshot
        ?.id
}
