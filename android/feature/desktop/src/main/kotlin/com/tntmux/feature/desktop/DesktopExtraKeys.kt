package com.tntmux.feature.desktop

import android.view.View
import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.extraKeysRows
import com.tntmux.core.input.rowsOf
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.withTileBounds
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalEngine
import com.tntmux.core.workspace.WorkspaceCommands
import com.tntmux.core.workspace.rowKeys
import com.tntmux.terminal.gl.TerminalFontGeometry
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow

/** Fits the extra keys above the IME and routes their presses to the focused tile. */
internal class DesktopExtraKeys(
    private val view: ExtraKeysRowView,
    private val owner: WorkspaceCommands,
    private val holder: DesktopStateHolder,
    private val geometry: TerminalFontGeometry,
    private val keyboard: DesktopKeyboard,
    private val runAction: (BindingAction) -> Unit,
    private val edit: () -> Unit,
    private val reserveHeight: (Int) -> Unit,
) {
    private val density = view.resources.displayMetrics.density
    private val preferences
        get() = owner.settings.state.value.preferences

    private var engine: TerminalEngine? = null
    private val requestKeyboard: () -> Unit = { keyboard.requested = true }
    private val measureCell: (Float) -> Pair<Float, Float> = { pixels ->
        geometry.cellWidth(pixels) to geometry.cellHeight(pixels)
    }

    fun show(
        rows: Int,
        covered: Boolean,
        focused: TerminalController?,
        enabled: Boolean,
        flows: MutableList<Flow<*>>,
    ) {
        val room = height(rows)
        if (room == 0 || covered) return hide(room)
        view.visibility = View.VISIBLE
        reserveHeight(room)
        val keys = preferences.rowKeys()
        // Until the tile connects its row still occupies its usual room.
        val showEdit = preferences.showExtraKeysEditButton
        if (focused == null) {
            retarget(null)
            return view.showInert(keys, rows, editKey = showEdit)
        }
        val pane = focused.engine
        retarget(pane)
        val latch = pane.modifierLatch
        flows += latch
        view.show(
            keys,
            rows,
            latch.value,
            enabled,
            { keyboard.pressExtraKey(focused, it) },
            focused::toggleModifier,
            runAction,
            { keyboard.typeMacro(focused, it.text) },
            edit,
            !holder.imeShown && !holder.keyboardRequested,
            showEdit,
            requestKeyboard,
        )
    }

    /** Keeps [room] for the row under a covering panel. */
    fun hide(room: Int) {
        retarget(null)
        view.visibility = View.GONE
        reserveHeight(room)
    }

    private fun retarget(next: TerminalEngine?) {
        if (next === engine) return
        engine?.clearModifiers()
        engine = next
        // A held key can repeat only into the pane that received its press.
        view.cancelKeys()
    }

    fun height(rows: Int): Int =
        if (rows == 0) 0 else rows * view.heightFor(preferences.rowKeys(), 1)

    /**
     * Optional rows yield to the tile's title and two rows of its terminal text. When the IME is
     * down, the always-visible row keeps its room even under panels and other routes.
     */
    fun rows(
        saved: SavedCollection?,
        shown: Boolean,
        covered: Boolean,
        availableWidth: Int,
        available: Int,
        reach: PixelRect?,
    ): Int {
        if (
            saved?.focusedTileId == null ||
                !(if (holder.imeShown) shown && !covered else preferences.keysWithoutKeyboard)
        )
            return 0
        val placed = saved.withTileBounds()
        val tile = placed.tiles.first { it.id == saved.focusedTileId }
        val keys = preferences.rowKeys()
        val rowHeight = view.heightFor(keys, 1)
        val sides =
            (if (preferences.showExtraKeysEditButton) 1 else 0) +
                if (
                    (!holder.imeShown && !holder.keyboardRequested) ||
                        owner.controller(tile.id) == null
                )
                    1
                else 0
        for (candidate in keys.rowsOf(preferences.extraKeyRows).size downTo 1) {
            val candidateLayout =
                desktopLayout(
                    placed,
                    availableWidth.coerceAtLeast(0),
                    (available - candidate * rowHeight).coerceAtLeast(0),
                    density,
                    holder.committed,
                    reach,
                )
            val zoom = if (candidateLayout.fullscreen != null) 1f else candidateLayout.camera.zoom
            val title = ((TITLE_BAR_DP * density).roundToInt() * zoom).roundToInt()
            if (
                extraKeysRows(
                    available,
                    availableWidth,
                    title,
                    geometry.cellHeight(intendedFont(placed, tile, zoom, reach)),
                    rowHeight,
                    candidate,
                    sides * rowHeight,
                    keys.isNotEmpty(),
                    (36 * density).roundToInt(),
                ) == candidate
            )
                return candidate
        }
        return 0
    }

    /**
     * Returns the font size, in pixels, that [tile] is meant to show at: its size at zoom one,
     * times its fullscreen scale while a tile is fullscreen and no gesture or unsaved camera shows
     * the desktop, or times [cameraZoom] otherwise. With whole-pixel rows on, the size snaps to
     * them. A tile without a grid counts as 80 by 24.
     */
    private fun intendedFont(
        saved: SavedCollection,
        tile: SavedTile,
        cameraZoom: Float,
        reach: PixelRect?,
    ): Float {
        val sized = tile.copy(grid = tile.grid ?: TerminalGrid(80, 24))
        val base = sized.zoomOneFontPixels(density, measureCell)!!
        val scale =
            if (saved.fullscreenTileId != null && holder.committed == null && reach == null)
                owner.state.value.fullscreenScales[tile.id] ?: 1f
            else cameraZoom
        val font = (base * scale).coerceIn(0.01f, 1024f)
        return if (preferences.wholePixelRows) geometry.wholePixelFont(font) else font
    }
}
