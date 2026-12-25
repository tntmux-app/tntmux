package com.tntmux.feature.desktop

import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.input.BindingAction
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.matchesHost
import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.ReconnectTiles
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.TileReconnector
import com.tntmux.core.workspace.TileWas
import com.tntmux.core.workspace.WorkspaceCommands
import com.tntmux.core.workspace.keysPaneFacts
import com.tntmux.core.workspace.lostTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Tile menu and drawer state, including picker actions that wait for a workspace edit. */
internal class DesktopMenus(
    private val owner: WorkspaceCommands,
    private val picker: TilePicker,
    private val reconnector: TileReconnector,
    private val host: (String) -> SavedHost?,
    private val chooseSession: (SavedTile) -> Unit,
    private val scope: () -> CoroutineScope?,
    private val shown: () -> Boolean,
    openLink: (String) -> Unit,
    copyLink: (String) -> Unit,
    runAction: (BindingAction) -> Unit,
    selectText: (String) -> Unit,
    private val schedule: () -> Unit,
) {
    val popups =
        DesktopPopups(
            ::newWindowIn,
            ::commandsFor,
            ::chooseTarget,
            openLink,
            copyLink,
            runAction,
            selectText,
        )
    private var titles: Map<String, String> = emptyMap()
    private var hostNames: Map<String, String> = emptyMap()
    private var pickerFailure: Pair<SavedCollection?, String>? = null

    val error: String?
        get() = pickerFailure?.takeIf { it.first === owner.state.value.saved }?.second

    fun clearError() {
        pickerFailure = null
    }

    fun menu(tile: SavedTile, anchor: PixelRect) =
        TileMenuAt(
            tile.id,
            titles[tile.id].orEmpty(),
            anchor,
            host(tile.hostId)?.address.orEmpty(),
        )

    fun updateTiles(
        saved: SavedCollection,
        names: Map<String, TileNames>,
        controllers: Map<String, TerminalController?>,
    ) {
        titles = names.mapValues { it.value.label }
        hostNames = names.mapValues { it.value.host }
        // The reconnect sheet reads the tiles as this frame draws them, and closes when its tile
        // goes.
        popups.reconnecting?.let { sheet ->
            if (saved.tiles.none { it.id == sheet }) reconnector.close()
            else popups.reconnectTiles = reconnectTiles(saved, names, controllers)
        }
    }

    fun updateDrawer(
        saved: SavedCollection,
        exiting: Boolean,
        fullscreen: String?,
        holder: DesktopStateHolder,
        focusedController: TerminalController?,
        navigationReady: Boolean,
        controllers: Map<String, TerminalController?>,
        flows: MutableList<Flow<*>>,
    ) {
        // A menu or a label, color, or program dialog whose tile went closes. An exit closes the
        // menu and the palette.
        popups.menu
            ?.takeIf { menu -> exiting || saved.tiles.none { it.id == menu.tileId } }
            ?.let { popups.menu = null }
        if (exiting) popups.palette = false
        popups.labeling
            ?.takeIf { id -> saved.tiles.none { it.id == id } }
            ?.let { popups.labeling = null }
        popups.coloring
            ?.takeIf { id -> saved.tiles.none { it.id == id } }
            ?.let { popups.coloring = null }
        popups.programming
            ?.takeIf { id -> saved.tiles.none { it.id == id } }
            ?.let { popups.programming = null }
        // The Program… dialog's pane, as its tile's terminal has it now.
        popups.program =
            popups.programming?.let { id ->
                controllers[id]?.let {
                    flows += listOf(it.state, it.programs.panes)
                    it.programPane()
                }
            }
        // What the drawer offers now. Resize panes and Rearrange panes end their own edit, or start
        // one on the focused
        // tile when it could take one (live, nothing pending, something to edit) and isn't being
        // moved or resized.
        val editMode = focusedController?.paneEditMode?.value ?: PaneEditMode.NONE
        val tileEditing = saved.focusedTileId?.let { holder.bounds(it) != null } == true
        fun canEdit(mode: PaneEditMode) =
            editMode == mode ||
                (!exiting &&
                    editMode == PaneEditMode.NONE &&
                    !tileEditing &&
                    focusedController?.canEditPanes(mode) == true)
        focusedController?.let { flows += it.programs.panes }
        popups.model =
            DrawerModel(
                editable = !exiting,
                keyboardRequested = holder.keyboardRequested,
                keyboardAvailable = holder.keyboardTarget != null,
                navigation = navigationReady,
                locate = saved.focusedTileId?.takeIf { fullscreen == null },
                labels = titles,
                hosts = hostNames,
                paneMode = editMode,
                canResize = canEdit(PaneEditMode.RESIZE),
                canRearrange = canEdit(PaneEditMode.REARRANGE),
                focusLive = focusedController?.state?.value is TerminalUiState.Live,
                focusPanes =
                    focusedController?.frame?.value?.panes?.count { it.snapshot.visible } ?: 0,
                inTmuxMode = focusedController?.keysPaneFacts()?.inMode == true,
            )
    }

    /**
     * The tiles of [saved] as the reconnect sheet reads them in this frame, by their [names] and
     * [controllers].
     */
    private fun reconnectTiles(
        saved: SavedCollection,
        names: Map<String, TileNames>,
        controllers: Map<String, TerminalController?>,
    ) =
        ReconnectTiles(
            titles,
            saved.tiles.associate { tile ->
                tile.id to
                    TileWas(
                        names.getValue(tile.id).session,
                        lastWindowName(
                            tile.windowId,
                            tile.windowName,
                            controllers[tile.id]?.windows?.value.orEmpty(),
                        ),
                    )
            },
            controllers
                .mapNotNull { (id, controller) ->
                    controller?.state?.value.lostTarget?.let { id to it }
                }
                .toMap(),
            controllers.filterValues { it?.state?.value is TerminalUiState.Live }.keys,
        )

    /**
     * Opens Choose session for [tileId]: its reconnect sheet, on its host as saved now. A tile
     * whose saved host was deleted, or one chosen before the hosts are read, picks a host from the
     * session route instead.
     */
    fun chooseTarget(tileId: String) {
        val tile = owner.state.value.saved!!.tiles.firstOrNull { it.id == tileId } ?: return
        val host = host(tile.hostId) ?: return chooseSession(tile)
        reconnector.open(tileId, host)
    }

    /**
     * Opens a new window in [tile]'s session, in a new tile, as the host's sessions screen does. A
     * failure shows in the desktop's alerts strip instead of on the sessions screen.
     */
    fun newWindow(tile: SavedTile) {
        if (picker.state.value.pending) return
        picker.newWindow(
            host(tile.hostId)?.takeIf(tile::matchesHost) ?: return chooseTarget(tile.id),
            SessionSummary(tile.sessionId, tile.sessionName.orEmpty(), 0u, 0u, "", tile.identity),
            "",
            onCreated = {},
        )
        showPickerError()
    }

    /**
     * Runs the tile menu's New window: opens a new window in [tileId]'s session, shown in that
     * tile. A failure shows as [newWindow]'s does. Does nothing while exiting or while the picker
     * is busy, or once the tile has gone.
     */
    private fun newWindowIn(tileId: String) {
        val state = owner.state.value
        if (state.exiting || picker.state.value.pending) return
        val tile = state.saved!!.tiles.firstOrNull { it.id == tileId } ?: return
        pickerFailure = null
        picker.newWindowIn(tile)
        showPickerError()
    }

    /**
     * Runs the tile menu's Commands…: focuses [tileId] and opens the palette for it, since the
     * palette's commands act on the focused tile. The palette opens once the focus has saved, and
     * only if the desktop still shows with nothing opened over it meanwhile. A chip's tap has
     * focused the tile already; an accessibility service's Menu action hasn't. Does nothing while
     * exiting, or once the tile has gone.
     */
    private fun commandsFor(tileId: String) {
        val state = owner.state.value
        if (state.exiting || state.saved!!.tiles.none { it.id == tileId }) return
        val focusing = owner.focus(tileId)
        scope()!!.launch { if (focusing.await() && shown() && !popups.open) popups.palette = true }
    }

    /**
     * Shows the picker's failure, once its action ends, in the alerts strip until the workspace
     * changes.
     */
    private fun showPickerError() {
        scope()?.launch {
            val error = picker.state.first { !it.pending }.error ?: return@launch
            picker.dismissError()
            pickerFailure = owner.state.value.saved to error
            schedule()
        }
    }
}
