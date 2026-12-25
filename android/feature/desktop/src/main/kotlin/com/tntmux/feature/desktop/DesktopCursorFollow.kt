package com.tntmux.feature.desktop

import android.content.res.Resources
import com.tntmux.core.model.DesktopViewport
import com.tntmux.terminal.gl.TerminalGlDesktopTerminal
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/**
 * How long after a key the view follows its terminal's cursor: the echo's round trip, with room to
 * spare.
 */
private const val FOLLOW_CURSOR_MILLIS = 2_000L

/**
 * The pane that takes keys, as placed at ([left], [top]), [column] and [row] cells into its
 * window's grid: where its cursor shows.
 */
internal class CursorAt(
    val key: PaneKey,
    val left: Int,
    val top: Int,
    val column: Int,
    val row: Int,
    val cellWidth: Float,
    val cellHeight: Float,
    val area: GridPanArea,
    val columns: Int,
    val terminal: TerminalGlDesktopTerminal,
)

/** Follows the typing pane's cursor first within its grid and then with the desktop camera. */
internal class DesktopCursorFollow(
    private val resources: Resources,
    private val density: Float,
    private val holder: DesktopStateHolder,
    private val scope: () -> CoroutineScope,
    private val saveViewport: (DesktopViewport) -> Deferred<Boolean>,
    private val schedule: () -> Unit,
) {
    // For a while after a key (until followUntil, in uptime), the view follows the cursor of the
    // pane typed into. followWatch watches that pane's screens apart from the desktop's flows, so
    // its output doesn't rebuild the desktop.
    private var followed: CursorAt? = null
    private var followUntil = 0L
    private var cursorAt: CursorAt? = null
    private var cursorChecked: Pair<Int, Int>? = null
    private var keyboardReveal = false
    private var lastRevealedPane: PaneKey? = null
    private val followDirection = CursorFollowDirection()
    private var followWatch: Pair<TerminalGlDesktopTerminal, Job>? = null

    fun place(
        at: CursorAt?,
        layout: DesktopLayout,
        fullDesktopHeight: Int,
        imeActive: Boolean,
    ) {
        // The pane typed into stays followed while it takes keys. Keys moving to another pane end
        // the follow.
        cursorAt = at
        if (at?.key != followed?.key || at?.terminal !== followed?.terminal) stop()
        watchFollow()
        val paneSwitched =
            imeActive && at != null && lastRevealedPane != null && at.key != lastRevealedPane
        if (paneSwitched) {
            holder.allowKeyboardCamera()
            keyboardReveal = true
        }
        if (imeActive && at != null) lastRevealedPane = at.key
        else if (!imeActive) lastRevealedPane = null
        if (keyboardReveal) {
            if (holder.keyboardCameraSuppressed) {
                keyboardReveal = false
            } else if (at != null) {
                keyboardReveal = false
                if (revealCursorForKeyboard(at, layout, fullDesktopHeight, paneSwitched)) return
            }
        }
        followCursor(layout, imeActive)
    }

    /** Schedules a one-shot minimal reveal of the active cursor above the soft keyboard. */
    fun revealForKeyboard() {
        keyboardReveal = true
    }

    /** Drops any pending keyboard reveal once the soft keyboard is no longer active. */
    fun cancelKeyboardReveal() {
        keyboardReveal = false
        lastRevealedPane = null
    }

    fun hide() {
        cursorAt = null
        cancelKeyboardReveal()
        stop()
    }

    /**
     * Follows the cursor of the pane that takes keys for a while after a key from the keyboard or
     * the extra keys reaches it, as the key's echo arrives. The terminal's own replies and a
     * macro's or a paste's text don't count. A key typed while a finger is on the desktop doesn't
     * either: the finger's gesture or drag is the user's.
     */
    fun typed() {
        val at = cursorAt ?: return
        if (followed == null || android.os.SystemClock.uptimeMillis() >= followUntil)
            followDirection.reset(at.terminal.cursor(allowProgramInputBox = true))
        followed = at
        followUntil = android.os.SystemClock.uptimeMillis() + FOLLOW_CURSOR_MILLIS
        cursorChecked = null
        watchFollow()
        schedule()
    }

    /** Stops following the cursor, as when the user moves the desktop, a tile, or a grid. */
    fun stop() {
        followed = null
        followDirection.reset(null)
        watchFollow()
    }

    /**
     * Watches the followed pane's screens. A screen whose cursor moved lays the desktop out again,
     * at most once a frame, and that layout checks the cursor against what shows.
     */
    private fun watchFollow() {
        val terminal = cursorAt?.takeIf { it.key == followed?.key }?.terminal
        if (terminal === followWatch?.first) return
        followWatch?.second?.cancel()
        followWatch = terminal?.let { t ->
            var seen = t.cursor(allowProgramInputBox = true)
            t to
                t.published
                    .onEach {
                        val cursor = t.cursor(allowProgramInputBox = true)
                        if (cursor != seen) {
                            seen = cursor
                            schedule()
                        }
                    }
                    .launchIn(scope())
        }
    }

    private fun cursorTargets(
        at: CursorAt,
        layout: DesktopLayout,
        context: com.tntmux.terminal.termlib.TerminalCursorContext,
    ): Pair<PixelRect, PixelRect> {
        val width =
            minOf(at.area.shown.columns, (layout.width / at.cellWidth).toInt()).coerceAtLeast(1)
        val target =
            context
                .target(
                    width,
                    minOf(at.area.shown.rows, (layout.height / at.cellHeight).toInt())
                        .coerceAtLeast(1),
                )
                .withHorizontalContext(width, at.columns)
        val c = context.cursor
        return PixelRect(c.column, c.row, c.columns, 1) to target
    }

    private fun gridRect(at: CursorAt, rect: PixelRect) =
        rect.copy(left = rect.left + at.column, top = rect.top + at.row)

    private fun pixelRect(at: CursorAt, rect: PixelRect, dxPx: Int = 0, dyPx: Int = 0): PixelRect {
        val left = (rect.left * at.cellWidth).roundToInt()
        val top = (rect.top * at.cellHeight).roundToInt()
        return PixelRect(
            at.left + dxPx + left,
            at.top + dyPx + top,
            ((rect.left + rect.width) * at.cellWidth).roundToInt() - left,
            ((rect.top + rect.height) * at.cellHeight).roundToInt() - top,
        )
    }

    private fun revealCursorForKeyboard(
        at: CursorAt,
        layout: DesktopLayout,
        fullDesktopHeight: Int,
        paneSwitched: Boolean,
    ): Boolean {
        fun clearOnPaneSwitch(): Boolean {
            if (paneSwitched && holder.clearKeyboardCamera()) {
                schedule()
                return true
            }
            return false
        }
        if (at.terminal.scrollController.scrollbackPosition != 0) return clearOnPaneSwitch()
        val context =
            at.terminal.cursorContext(
                resources.configuration.locales[0],
                allowProgramInputBox = true,
            ) ?: return clearOnPaneSwitch()
        val (cursorCell, target) = cursorTargets(at, layout, context)
        val gridCursor = gridRect(at, cursorCell)
        val gridTarget = gridRect(at, target)
        if (layout.fullscreen != null) {
            // While fullscreen waits on tmux's debounced resize, pan the clipped grid so bottom
            // rows stay visible above the keyboard immediately.
            holder
                .pan(at.key.tileId)
                .following(gridCursor, gridTarget, at.area, CursorFollowMode.MINIMAL)
                ?.let { pan ->
                    holder.setPan(at.key.tileId, pan)
                    schedule()
                    return true
                }
            return false
        }
        val baseCamera = layout.baseCamera
        val tile = layout.tiles.first { it.tile.id == at.key.tileId }
        val baseTileRect = tile.tile.bounds!!.desktopPixels(baseCamera, density)
        val dxPx = baseTileRect.left - tile.rect.left
        val dyPx = baseTileRect.top - tile.rect.top
        val visibleBeforeKeyboard =
            layout.width > 0 &&
                fullDesktopHeight > 0 &&
                baseTileRect.left < layout.width &&
                baseTileRect.left + baseTileRect.width > 0 &&
                baseTileRect.top < fullDesktopHeight &&
                baseTileRect.top + baseTileRect.height > 0
        if (!visibleBeforeKeyboard) {
            if (holder.clearKeyboardCamera()) {
                schedule()
                return true
            }
            return false
        }
        holder
            .pan(at.key.tileId)
            .following(gridCursor, gridTarget, at.area, CursorFollowMode.MINIMAL)
            ?.let { pan ->
                holder.setPan(at.key.tileId, pan)
                keyboardReveal = true
                schedule()
                return true
            }
        val shifted =
            baseCamera.followingContext(
                pixelRect(at, cursorCell, dxPx, dyPx),
                pixelRect(at, target, dxPx, dyPx),
                layout.width,
                layout.height,
                density,
                baseTileRect,
                CursorFollowMode.MINIMAL,
            )
        if (shifted != null) {
            if (holder.keyboardCamera != shifted) {
                holder.setKeyboardCamera(baseCamera, shifted)
                schedule()
                return true
            }
        } else if (holder.clearKeyboardCamera()) {
            schedule()
            return true
        }
        return false
    }

    /**
     * Brings the followed pane's cursor into view as it moves. A clipped grid pans to it first;
     * when the grid needn't pan, the camera follows within the tile's bounds and is saved (or kept
     * transient while the soft keyboard is active). Rightward motion keeps the word's context, and
     * a line return moves as little as it can while it reveals the edited word. Only a cursor not
     * yet checked moves anything, so the user's own pans stand. Nothing follows while the view is
     * back in history, or in fullscreen, whose grid fits the screen. A tile wholly off the desktop
     * isn't laid out, so it isn't followed. [place] calls this once it has placed the tiles in
     * [layout], so it measures what shows.
     */
    private fun followCursor(layout: DesktopLayout, imeActive: Boolean) {
        val at = cursorAt?.takeIf { it.key == followed?.key } ?: return
        if (android.os.SystemClock.uptimeMillis() >= followUntil) return stop()
        // Fullscreen's grid fits the screen: nothing to follow there.
        if (layout.fullscreen != null) return stop()
        if (at.terminal.scrollController.scrollbackPosition != 0) return
        val context =
            at.terminal.cursorContext(
                resources.configuration.locales[0],
                allowProgramInputBox = true,
            ) ?: return
        val cursor = context.logicalCursor
        if (cursor == cursorChecked) return
        cursorChecked = cursor
        val mode = followDirection.observe(cursor)
        val (cursorCell, target) = cursorTargets(at, layout, context)
        holder
            .pan(at.key.tileId)
            .following(gridRect(at, cursorCell), gridRect(at, target), at.area, mode)
            ?.let { pan ->
                holder.setPan(at.key.tileId, pan)
                cursorChecked = null
                schedule()
                return
            }
        val tile = layout.tiles.first { it.tile.id == at.key.tileId }
        val camera =
            layout.camera.followingContext(
                pixelRect(at, cursorCell),
                pixelRect(at, target),
                layout.width,
                layout.height,
                density,
                tile.rect,
                mode,
            ) ?: return
        if (imeActive || holder.keyboardCamera != null) {
            holder.setKeyboardCamera(layout.baseCamera, camera)
            schedule()
            return
        }
        val edit = holder.commitCamera(camera)
        schedule()
        scope().launch {
            saveViewport(camera).await()
            if (holder.cameraSaved(edit)) schedule()
        }
    }
}
