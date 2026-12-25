package com.tntmux.feature.desktop

import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalEngine
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.paneLabels
import com.tntmux.terminal.gl.TerminalGlDesktopTerminal
import kotlinx.coroutines.flow.Flow

/** Input targets and screen-reader facts from the terminals the renderer placed in one frame. */
internal class DesktopPaneTargets(
    val cursor: CursorAt?,
    val keyPane: TerminalEngine?,
    val keyTile: TerminalController?,
    val touch: TileTouchTarget?,
    val live: Pair<PaneKey, TerminalGlDesktopTerminal>?,
    val terminals: Map<String, () -> DesktopTerminalFacts>,
)

/** Binds each rendered pane to its keyboard, touch, and accessibility behavior. */
internal class DesktopPaneReader(
    private val renderer: DesktopRenderer,
    private val holder: DesktopStateHolder,
    private val chrome: DesktopChromePainter,
    private val lastAnnouncement: (PaneKey) -> String?,
) {
    fun read(
        next: DesktopScene,
        look: DesktopLook,
        controllers: Map<String, TerminalController?>,
        inputs: Map<String, TileInput>,
        listening: Boolean,
        flows: MutableList<Flow<*>>,
        readFlows: MutableList<Flow<*>>,
    ): DesktopPaneTargets {
        var liveAt: Pair<PaneKey, TerminalGlDesktopTerminal>? = null
        var inputAt: CursorAt? = null
        var keyPane: TerminalEngine? = null
        var keyTile: TerminalController? = null
        var shownInTile: TileTouchTarget? = null
        // What the accessibility tree says about each shown terminal.
        val terminals = HashMap<String, () -> DesktopTerminalFacts>()
        for (shown in next.tiles.values) {
            val tile = shown.tile
            val id = tile.tile.id
            val frame = shown.frame ?: continue
            val placed = shown.panes ?: continue
            val controller = controllers[id]
            val input = inputs.getValue(id)
            val state = input.state
            val interactive = input.interactive
            val program = look.tiles.getValue(id).program
            val takesInput = shown.takesInput
            val touchPanes = LinkedHashMap<ULong, PaneTouchTarget>()
            var focusedPane: ULong? = null
            shown.pan?.let { holder.setPan(id, it) }
            val readable = HashMap<ULong, TerminalGlDesktopTerminal>()
            for (pane in placed.panes) {
                val key = PaneKey(id, pane.pane.snapshot.id)
                val terminal = renderer.placed(key) ?: continue
                val p = pane.pane.snapshot
                // The focused tile's focused pane takes keys while its window isn't switching, and
                // its cursor blinks.
                val takes = takesInput && (state as? TerminalUiState.Live)?.paneId == p.id
                terminal.keyboard(takes, pane.pane.engine.modifierManager, program, key)
                if (takes) {
                    keyPane = pane.pane.engine
                    keyTile = controller
                    focusedPane = p.id
                }
                // The view follows this cursor after a key, except during a pane edit, which holds
                // the grid unpanned.
                if (takes && !shown.editing)
                    inputAt =
                        CursorAt(
                            key,
                            pane.left,
                            pane.top,
                            p.x.toInt(),
                            p.y.toInt(),
                            placed.cellWidth,
                            placed.cellHeight,
                            placed.area,
                            p.width.toInt(),
                            terminal,
                        )
                if (shown.scrolls)
                    touchPanes[p.id] =
                        PaneTouchTarget(
                            p.id,
                            pane.left.toFloat(),
                            pane.top.toFloat(),
                            placed.cellWidth,
                            placed.cellHeight,
                            p.width.toInt(),
                            p.height.toInt(),
                            pane.width.toFloat(),
                            pane.height.toFloat(),
                            pane.pane.engine,
                            terminal,
                        )
                readable[p.id] = terminal
                if (takes && next.readsLines) liveAt = key to terminal
            }
            // The terminal's facts for the accessibility tree: its state, its panes, and a pane
            // edit's overlay.
            if (listening) {
                flows += controller!!.paneTitles
                val reads = next.readsLines
                if (reads) readable.values.forEach { readFlows += it.shown }
                val labels = paneLabels(frame, chrome.strings.pane, controller.paneTitles.value)
                val mode = controller.paneEditMode.value
                val content = shown.content
                val gridClip = shown.clip
                val cellHeight = placed.cellHeight
                terminals[id] = {
                    // The facts cover every placed pane, and the lines of each pane that has a
                    // terminal yet.
                    chrome.strings.desktopTerminalFacts(
                        state,
                        interactive,
                        content,
                        gridClip,
                        placed.panes.map { pane ->
                            val key = PaneKey(id, pane.pane.snapshot.id)
                            DesktopPaneShown(
                                key.paneId,
                                PixelRect(pane.left, pane.top, pane.width, pane.height),
                                cellHeight,
                                readable[key.paneId]?.takeIf { reads }?.readRows().orEmpty(),
                                lastAnnouncement(key),
                            )
                        },
                        labels,
                        mode,
                    )
                }
            }
            // A frame shows only with a controller, so the controller isn't null here.
            if (id == next.inTile) {
                shownInTile =
                    TileTouchTarget(
                        id,
                        controller!!,
                        focusedPane,
                        touchPanes,
                        allowsRemoteInput = takesInput,
                        allowsLocalInspect = shown.allowsLocalInspect,
                    )
            }
        }
        return DesktopPaneTargets(inputAt, keyPane, keyTile, shownInTile, liveAt, terminals)
    }
}
