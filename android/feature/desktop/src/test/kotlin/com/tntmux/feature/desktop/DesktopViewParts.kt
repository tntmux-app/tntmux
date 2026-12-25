package com.tntmux.feature.desktop

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import com.tntmux.terminal.gl.TerminalGlDesktopView

// The parts of a DesktopView that tests reach: its child views and the accessibility provider
// that the platform asks it for, as a user's tools do, and where its scene places the terminal
// that takes touches and the selection.

private val DesktopView.childViews: List<View>
    get() = (0 until childCount).map(::getChildAt)

/** The GL desktop, which draws the tiles. */
internal val DesktopView.glView: TerminalGlDesktopView
    get() = childViews.filterIsInstance<TerminalGlDesktopView>().single()

/** The extra-keys row. */
internal val DesktopView.extraKeysRow: ExtraKeysRowView
    get() = childViews.filterIsInstance<ExtraKeysRowView>().single()

/** The alerts strip: the workspace's error, then the notifications banner. */
internal val DesktopView.alertsStrip: ViewGroup
    get() = childViews.filterIsInstance<LinearLayout>().single { it !is ExtraKeysRowView }

/** The provider of the desktop's virtual accessibility tree. */
internal val DesktopView.accessibilityProvider: DesktopAccessibilityProvider
    get() = accessibilityNodeProvider as DesktopAccessibilityProvider

/** A pane where the last frame laid it out, in the desktop's pixels. */
internal class TerminalPaneAt(
    val id: ULong,
    val left: Float,
    val top: Float,
    val cellWidth: Float,
    val cellHeight: Float,
    val columns: Int,
    val rows: Int,
) {
    /** Whether ([x], [y]) is on one of the pane's cells. */
    fun holds(x: Float, y: Float) =
        x >= left && x < left + columns * cellWidth && y >= top && y < top + rows * cellHeight
}

/** The selection that the last frame showed, on whichever pane holds it. */
internal fun DesktopView.selectionShown(): SelectionGeometry? =
    scene.value.tiles.values.firstNotNullOfOrNull { it.selection }

/** The panes of the tile whose terminal takes touches, the focused one, as its scene lays them. */
internal fun DesktopView.terminalPanes(): List<TerminalPaneAt> {
    val scene = scene.value
    val panes = scene.tiles.getValue(scene.inTile!!).panes!!
    return panes.panes.map {
        val pane = it.pane.snapshot
        TerminalPaneAt(
            pane.id,
            it.left.toFloat(),
            it.top.toFloat(),
            panes.cellWidth,
            panes.cellHeight,
            pane.width.toInt(),
            pane.height.toInt(),
        )
    }
}
