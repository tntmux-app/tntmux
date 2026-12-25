package com.tntmux.feature.desktop

import androidx.compose.runtime.snapshotFlow
import com.tntmux.core.workspace.TerminalEngine
import com.tntmux.programs.ProgramPlugin
import com.tntmux.terminal.gl.TerminalGlChrome
import com.tntmux.terminal.gl.TerminalGlChromeItem
import com.tntmux.terminal.gl.TerminalGlChromeLayer
import com.tntmux.terminal.gl.TerminalGlDesktopTerminal
import com.tntmux.terminal.gl.TerminalGlDesktopView
import com.tntmux.terminal.gl.TerminalGlFill
import com.tntmux.terminal.gl.TerminalGlPreview
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.transform
import org.connectbot.terminal.SelectionMode
import org.connectbot.terminal.TerminalEmulator

/** A pane of a tile on the desktop. */
internal data class PaneKey(val tileId: String, val paneId: ULong)

/**
 * What a tile's chrome shows besides its [TileScene]: its title bar's [title], [host], and [color],
 * the label of the [program] that takes its keys, and whether its window is [switching]. Its panes
 * label their scroll-to-bottom control `Live` while it's [live] and `Bottom` while viewing a
 * dismissed stale frame. While it's in the foreground ([notices]), its notices show, with its
 * window switch's [switchError]. A resize in cells shows its grid's [size], and its grip shows its
 * [notice]. While Settings › Developer shows frame-rate classes ([rated]), a mark shows its
 * output's frame rate: [fps], or null for the full rate.
 */
internal class TileLook(
    val title: String,
    val host: String,
    val color: Int?,
    val program: ProgramPlugin?,
    val switching: Boolean,
    val live: Boolean,
    val notices: Boolean,
    val switchError: String?,
    val size: String?,
    val notice: String?,
    val rated: Boolean,
    val fps: Int?,
)

/**
 * What a frame draws besides its [DesktopScene]: the [tiles]' looks, by ID, the step of a switching
 * window's [spin]ner, and the claimed keyboard pull, [pull] pixels tall and [pullOpens] once past
 * halfway. The [selected] pane shows its selection, and a pane edit shows its chrome ([edit], by
 * its tile's ID). A camera move shows as [preview].
 */
internal class DesktopLook(
    val tiles: Map<String, TileLook>,
    val spin: Int,
    val pull: Int?,
    val pullOpens: Boolean,
    val selected: PaneKey?,
    val edit: Pair<String, List<TerminalGlChromeItem>>?,
    val preview: TerminalGlPreview,
)

/**
 * Draws the desktop's scenes on [gl] (docs/rendering.md, "The GL desktop"). Each pane that shows
 * has a GL terminal on its emulator, at its tile's text size, and [render] sizes it to the pane and
 * places it in its tile. [chrome] paints the tiles' title bars, notices, and marks, and the
 * desktop's own, into one [TerminalGlChrome].
 *
 * A pane presents its emulator to its engine while it has a terminal, and dismisses it when the
 * terminal goes ([dismissHidden], [dismissAll]). Use it on the main thread. Call [render] inside
 * the frame's [TerminalGlDesktopView.update] block, so that the chrome and the terminals' places
 * reach the same GL frame.
 */
internal class DesktopRenderer(
    private val gl: TerminalGlDesktopView,
    private val chrome: DesktopChromePainter,
) {
    private val panes = HashMap<PaneKey, ShownPane>()
    // The panes that the last frame placed.
    private val placed = HashSet<PaneKey>()

    /** The terminal on [key]'s pane, which shows until the frame that drops it ends. */
    operator fun get(key: PaneKey): TerminalGlDesktopTerminal? = panes[key]?.terminal

    /** The terminal on [key]'s pane, while the last frame placed it. */
    fun placed(key: PaneKey): TerminalGlDesktopTerminal? = if (key in placed) this[key] else null

    /**
     * Draws [scene], with what [look] adds, and sets the frame's chrome and preview. Each pane with
     * an emulator gets its terminal, sized to the pane and clipped to its tile's terminal area,
     * since a pan moves it beyond. A pane back in its history shows how far back, with a Live (or
     * Bottom, when disconnected) button that acts while local inspection is allowed and no pane
     * edit runs. Adds the flows that change what it drew to [flows], and returns whether the
     * selected pane's selection showed.
     */
    fun render(
        scene: DesktopScene,
        look: DesktopLook,
        flows: MutableList<Flow<*>>,
    ): SelectionGeometry? {
        // A frame draws a workspace's scene, which has its page's layout.
        val layout = scene.layout!!
        val desktop = scene.desktop
        placed.clear()
        val layers = ArrayList<TerminalGlChromeLayer>()
        if (layout.tiles.isEmpty()) layers += TerminalGlChromeLayer(-1f, chrome.hint(desktop))
        // A claimed keyboard pull draws above every tile.
        look.pull?.let {
            layers +=
                TerminalGlChromeLayer(
                    layout.tiles.size.toFloat(),
                    chrome.keyboardPull(desktop, it, look.pullOpens),
                )
        }
        var selectionShown: SelectionGeometry? = null
        for (shown in scene.tiles.values) {
            val tile = shown.tile
            val id = tile.tile.id
            val tileLook = look.tiles.getValue(id)
            val grids = ArrayList<IntArray>()
            // Chrome over the tile's terminals: its body and notices over its content, and the
            // history notice of each pane that is back in history. On a dismissed disconnected
            // tile, lay out its compact status notice first so scrolled panes place their Bottom
            // history pill directly underneath it rather than colliding with Show.
            val over = ArrayList<TerminalGlChromeItem>()
            val disconnectedNotices =
                if (!tileLook.live && tileLook.notices && shown.notices.isNotEmpty()) {
                    chrome.notices(
                        tile.copy(bar = tile.bar + shown.row),
                        shown.notices,
                        tileLook.switchError,
                        layout.area,
                    )
                } else {
                    null
                }
            val historyTile =
                disconnectedNotices
                    ?.filterIsInstance<TerminalGlFill>()
                    ?.maxOfOrNull { it.bottom }
                    ?.let { bottom -> tile.copy(bar = maxOf(tile.bar, bottom - tile.rect.top)) }
                    ?: tile
            val panes = shown.panes
            if (shown.frame != null && panes != null) {
                val content = shown.content
                for (pane in panes.panes) {
                    flows += pane.pane.engine.emulator
                    val emulator = pane.pane.engine.emulator.value ?: continue
                    val key = PaneKey(id, pane.pane.snapshot.id)
                    placed += key
                    val terminal = terminal(key, pane.pane.engine, emulator, panes.fontPixels)
                    val p = pane.pane.snapshot
                    terminal.size(p.height.toInt(), p.width.toInt())
                    // A tile that isn't exposed places its terminal with an empty clip.
                    val r = tile.rect
                    if (tile.exposed)
                        terminal.place(
                            pane.left.toFloat(),
                            pane.top.toFloat(),
                            maxOf(pane.left, r.left),
                            maxOf(pane.top, content.top),
                            minOf(pane.left + pane.width, r.left + r.width),
                            minOf(pane.top + pane.height, r.top + r.height),
                            tile.index.toFloat(),
                        )
                    else terminal.place(0f, 0f, 0, 0, 0, 0, tile.index.toFloat())
                    val right = pane.left + (p.width.toInt() * panes.cellWidth).roundToInt()
                    val bottom = pane.top + (p.height.toInt() * panes.cellHeight).roundToInt()
                    grids += intArrayOf(pane.left, pane.top, right, bottom)
                    flows += this.panes.getValue(key).history
                    val back = terminal.scrollController.scrollbackPosition
                    // The notice shows while the tile's terminal is visible without a covering
                    // body: live tiles offer Live, and dismissed stale tiles offer Bottom.
                    if (back > 0 && shown.live && shown.body == null) {
                        over +=
                            chrome.history(
                                historyTile,
                                p.id,
                                PixelRect(
                                    pane.left,
                                    pane.top,
                                    right - pane.left,
                                    bottom - pane.top,
                                ),
                                back,
                                shown.allowsLocalInspect && !shown.editing,
                                layout.area,
                                live = tileLook.live,
                            )
                    }
                    // The selection shows where the scene places it, while its terminal keeps it
                    // (a new emulator comes without it), and follows the text as output arrives.
                    val selection = shown.selection
                    if (key == look.selected && selection != null && terminal.selection.active) {
                        flows += terminal.selection.snapshots
                        selectionShown = selection
                        over += selection(selection, tile.content)
                    }
                }
                if (shown.editing) look.edit?.takeIf { it.first == id }?.let { over += it.second }
                // On the focused tile, chevrons mark the grid's clipped edges, over its selection
                // too.
                val gridClip = shown.clip
                if (gridClip != null && tile.focused)
                    over += chrome.clipMarks(content, gridClip.edges)
            }
            // The tile's body, which shows where no live terminal does, or over a stale one.
            shown.body?.let { over += chrome.body(tile, it, layout.area) }
            // A tile shows its notices while it's live (or viewing a dismissed stale frame), and a
            // window switch's error in any state.
            if (disconnectedNotices != null) {
                over += disconnectedNotices
            } else if (tileLook.notices) {
                over +=
                    chrome.notices(
                        tile.copy(bar = tile.bar + shown.row),
                        shown.notices,
                        tileLook.switchError,
                        layout.area,
                    )
            }
            // The tile's frame-rate class, drawn over all of it while Settings › Developer shows
            // frame-rate classes.
            val mark =
                if (tileLook.rated) chrome.rateMark(tile, tileLook.fps, layout.area)
                else emptyList()
            if (tile.exposed)
                layers +=
                    TerminalGlChromeLayer(
                        tile.index.toFloat(),
                        chrome.under(
                            tile,
                            tileLook.title,
                            tileLook.host,
                            look.spin.takeIf { tileLook.switching },
                            layout.fullscreen != null,
                            shown.live,
                            layout.area,
                            tileLook.color,
                            tileLook.program?.label.orEmpty(),
                        ),
                        over +
                            chrome.over(
                                tile,
                                grids,
                                layout.fullscreen != null,
                                layout.area,
                                tileLook.size,
                                tileLook.notice,
                            ) +
                            mark,
                    )
        }
        // Chevrons mark where the desktop's edges clip the focused tile. They draw above every tile
        // and below the keyboard pull and the alerts.
        scene.focusedClip?.let { clip ->
            layers +=
                TerminalGlChromeLayer(
                    layout.tiles.size - 0.5f,
                    chrome.clipMarks(desktop, clip.edges),
                )
        }
        // In fullscreen, the workspace's error lies over the tile's bottom, so it never refits the
        // tmux window.
        scene.error
            ?.takeIf { layout.fullscreen != null }
            ?.let {
                layers +=
                    TerminalGlChromeLayer(layout.tiles.size + 1f, chrome.alerts(desktop, it, null))
            }
        gl.setChrome(TerminalGlChrome(DesktopColors.BACKGROUND, layers))
        gl.setPreview(look.preview)
        return selectionShown
    }

    /** Shows only [text] on the [desktop], as while the workspace loads. */
    fun status(desktop: PixelRect, text: String) {
        gl.setChrome(
            TerminalGlChrome(
                DesktopColors.BACKGROUND,
                listOf(TerminalGlChromeLayer(0f, chrome.status(desktop, text))),
            ),
        )
    }

    /** Draws nothing: no chrome, and no camera move. */
    fun clear() {
        gl.setChrome(TerminalGlChrome(DesktopColors.BACKGROUND, emptyList()))
        gl.setPreview(TerminalGlPreview.NONE)
    }

    /** Releases the terminals of the panes that the last frame didn't place. */
    fun dismissHidden() {
        for (key in panes.keys - placed) dismiss(key)
    }

    /** Releases every pane's terminal. */
    fun dismissAll() {
        for (key in panes.keys.toList()) dismiss(key)
        placed.clear()
    }

    /**
     * Draws a [selection] within [clip]: its highlighted rows, and its handles, which a line
     * selection draws as bars.
     */
    private fun selection(
        selection: SelectionGeometry,
        clip: PixelRect,
    ): List<TerminalGlChromeItem> {
        val out = ArrayList<TerminalGlChromeItem>()
        for (r in selection.highlights) out +=
            TerminalGlFill(
                maxOf(r.left, clip.left),
                maxOf(r.top, clip.top),
                minOf(r.left + r.width, clip.left + clip.width),
                minOf(r.top + r.height, clip.top + clip.height),
                chrome.palette.selection,
            )
        val (start, end) = selection.handles
        val (startDown, endDown) = selection.handlePointsDown
        if (selection.mode == SelectionMode.LINE) {
            start?.let { chrome.lineHandle(it, clip) }?.let(out::add)
            end?.let { chrome.lineHandle(it, clip) }?.let(out::add)
        } else {
            start?.let { chrome.handle(it, clip, pointsDown = startDown) }?.let(out::add)
            end?.let { chrome.handle(it, clip, pointsDown = endDown) }?.let(out::add)
        }
        return out
    }

    private fun terminal(
        key: PaneKey,
        engine: TerminalEngine,
        emulator: TerminalEmulator,
        fontPixels: Float,
    ): TerminalGlDesktopTerminal {
        val shown = panes[key]
        if (shown != null && shown.engine === engine && shown.emulator === emulator) {
            if (shown.fontPixels == fontPixels) return shown.terminal
            // A new text size makes a new terminal on the same emulator, which stays presented
            // throughout.
            val terminal = gl.terminal(emulator, fontPixels)
            shown.terminal.release()
            panes[key] = ShownPane(engine, emulator, fontPixels, terminal)
            return terminal
        }
        dismiss(key)
        engine.onEmulatorPresented(emulator)
        val terminal = gl.terminal(emulator, fontPixels)
        panes[key] = ShownPane(engine, emulator, fontPixels, terminal)
        return terminal
    }

    private fun dismiss(key: PaneKey) {
        val pane = panes.remove(key) ?: return
        pane.terminal.release()
        pane.engine.onEmulatorDismissed(pane.emulator)
    }

    private class ShownPane(
        val engine: TerminalEngine,
        val emulator: TerminalEmulator,
        val fontPixels: Float,
        val terminal: TerminalGlDesktopTerminal,
    ) {
        /**
         * Changes to the pane's history notice: entering or leaving history at once, and how far
         * back at most every [HISTORY_NOTICE_MILLIS], since output moves the position each frame
         * while the pane sits back. The user's own scrolls lay out at once. Nothing runs while the
         * position stays put, which `sample` couldn't do: it ticks every period for as long as the
         * pane shows.
         */
        val history: Flow<Any> =
            merge<Any>(
                snapshotFlow { terminal.scrollController.scrollbackPosition > 0 },
                snapshotFlow { terminal.scrollController.scrollbackPosition }
                    .conflate()
                    .transform { position ->
                        emit(position)
                        delay(HISTORY_NOTICE_MILLIS)
                    },
            )
    }

    private companion object {
        /** How often, at most, a history notice's count follows output. */
        const val HISTORY_NOTICE_MILLIS = 500L
    }
}
