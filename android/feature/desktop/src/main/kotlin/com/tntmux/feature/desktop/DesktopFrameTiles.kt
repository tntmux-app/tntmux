package com.tntmux.feature.desktop

import com.tntmux.core.connections.TerminalWindow
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.WorkspaceCommands
import com.tntmux.core.workspace.lostTarget
import com.tntmux.core.workspace.signInHost
import com.tntmux.core.workspace.staleEpochMillis
import kotlinx.coroutines.flow.Flow

/** Reads the workspace and its tile controllers for a frame of the desktop. */
internal class DesktopFrameTiles(
    private val owner: WorkspaceCommands,
    private val chrome: DesktopChromePainter,
    private val selection: DesktopSelection,
    private val presentation: DesktopPresentation,
    private val staleClock: () -> StaleClock,
    private val isOverlayDismissed: (String, Long?) -> Boolean = { _, _ -> false },
) {
    fun controllers(
        saved: SavedCollection,
        flows: MutableList<Flow<*>>,
    ): Map<String, TerminalController?> {
        val controllers = saved.tiles.associate { it.id to owner.controller(it.id) }
        for (controller in controllers.values.filterNotNull()) {
            flows +=
                listOf(
                    controller.state,
                    controller.frame,
                    controller.windows,
                    controller.binding,
                    controller.windowSwitch,
                    controller.presentationForeground,
                    controller.outputSuspended,
                )
        }
        return controllers
    }

    /**
     * Present each visible tile before reading it. Presenting can immediately suspend its output.
     */
    fun read(
        layout: DesktopLayout,
        controllers: Map<String, TerminalController?>,
        names: Map<String, TileNames>,
        editing: TerminalController?,
        keyboardRequested: Boolean,
        exiting: Boolean,
        covering: Boolean,
        now: Long,
        flows: MutableList<Flow<*>>,
    ): Map<String, TileInput> {
        val inputs = HashMap<String, TileInput>()
        for (tile in layout.tiles) {
            if (!tile.shows(keyboardRequested, exiting, covering)) continue
            val id = tile.tile.id
            val controller = controllers[id]
            if (controller != null) presentation.show(id, controller, tile.partial)
            inputs[id] =
                tileInput(
                    tile.tile,
                    controller,
                    controller != null && editing === controller,
                    exiting,
                    now,
                    names.getValue(id),
                    flows,
                )
        }
        return inputs
    }

    /**
     * Reads a shown [tile]'s terminal for the scene: its [controller]'s, if it has one, with a pane
     * edit's [editing], and the body and notices that its chrome shows as of [now]. The flows that
     * change them join [flows].
     */
    private fun tileInput(
        tile: SavedTile,
        controller: TerminalController?,
        editing: Boolean,
        exiting: Boolean,
        now: Long,
        names: TileNames,
        flows: MutableList<Flow<*>>,
    ): TileInput {
        val state = controller?.state?.value
        val foreground = controller?.presentationForeground?.value ?: true
        // A refreshing terminal takes no keys.
        val interactive = controller?.outputSuspended?.value != true
        val signIn = controller?.let {
            flows += it.signIns
            it.signIns.value[it.signInHost]
        }
        val frame = controller?.frame?.value
        val dismissed = frame != null && isOverlayDismissed(tile.id, state.staleEpochMillis())
        val rawBody =
            chrome.strings.tileBody(
                controller != null,
                state,
                foreground,
                owner.state.value.attention[tile.id],
                signIn,
                !exiting,
                now,
                goneTarget(tile, state, names, controller?.windows?.value.orEmpty()),
                staleClock,
            )
        val hideOverlay = dismissed && rawBody?.overlay == true
        val body = rawBody.takeUnless { hideOverlay }
        val selected = selection.inputFor(tile.id)
        // A tile shows its notices while it's live in the foreground, or a compact disconnected
        // status notice with Show when the user hid the reconnect overlay over a stale frame.
        val notices =
            controller
                ?.takeIf { foreground }
                ?.let {
                    flows +=
                        listOf(it.gridUpdate, it.focusError, it.paneEditUpdate, it.programs.panes)
                    when {
                        state is TerminalUiState.Live -> {
                            val facts = it.programs.panes.value.facts[state.paneId]
                            chrome.strings.tileNotices(
                                !interactive,
                                state.paused,
                                interactive,
                                it.gridUpdate.value,
                                it.focusError.value,
                                it.paneEditUpdate.value,
                                inTmuxMode = facts?.inMode == true,
                                tmuxMode = facts?.mode,
                                flowControl = state.flowControl,
                            )
                        }
                        hideOverlay && state != null ->
                            listOf(chrome.strings.disconnectedNotice(state, now))
                        else -> null
                    }
                }
                .orEmpty()
        return TileInput(
            state,
            foreground,
            frame,
            controller?.windowSwitch?.value?.pending == true,
            interactive,
            editing,
            body,
            notices,
            selected,
            overlayDismissed = hideOverlay,
        )
    }

    /**
     * Returns what the body of a tile whose target has gone names, by its [names]: its session,
     * live or remembered; its window, by its last name listed among [windows] or the name it was
     * chosen by; and its host's friendly name. Returns null while nothing has gone.
     */
    private fun goneTarget(
        tile: SavedTile,
        state: TerminalUiState?,
        names: TileNames,
        windows: List<TerminalWindow>,
    ): TileTarget? {
        if (state.lostTarget == null) return null
        return TileTarget(
            names.session,
            lastWindowName(tile.windowId, tile.windowName, windows),
            names.hostName,
        )
    }
}
