package com.tntmux.feature.desktop

import android.content.res.Resources
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.TmuxTargetService
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.WorkspaceCommands
import com.tntmux.core.workspace.run
import com.tntmux.core.workspace.tileFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/** A tile opened by [TilePicker]; [reveal] is false when an existing tile was rebound in place. */
data class OpenedTile(val tileId: String, val reveal: Boolean)

/**
 * Session and window selection actions. One action runs at a time and its failure stays visible. An
 * already-tiled window is revealed and never duplicated or attached. Completions are published in
 * [opened] for whichever navigation is current, so an action outliving its screen or activity never
 * calls stale callbacks.
 */
class TilePicker(
    private val resources: Resources,
    private val collection: WorkspaceCommands,
    private val targets: TmuxTargetService,
    private val scope: CoroutineScope,
    private val catalogWaitMillis: Long = 5_000,
) {
    data class State(val pending: Boolean = false, val error: String? = null)

    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState

    private val mutableOpened = MutableStateFlow<OpenedTile?>(null)
    /** The tile opened by the last completed action, until [openedHandled]. */
    val opened: StateFlow<OpenedTile?> = mutableOpened

    fun openedHandled(opened: OpenedTile) {
        mutableOpened.compareAndSet(opened, null)
    }

    /**
     * [window] null opens the session's current window, focusing an existing tile of that session
     * unless [replaceTileId] rebinds an existing tile in place.
     */
    fun pick(
        host: SavedHost,
        session: SessionSummary,
        window: WindowSummary?,
        replaceTileId: String? = null,
    ) = run { add(host, session, window, replaceTileId) }

    fun newWindow(
        host: SavedHost,
        session: SessionSummary,
        name: String,
        onCreated: () -> Unit,
        replaceTileId: String? = null,
    ) = run {
        val created = targets.newWindow(host, session, name)
        onCreated()
        add(host, created.session, created.window, replaceTileId)
    }

    /**
     * A new window in [tile]'s session, shown in that tile (the tile menu's New window). Refused
     * before tmux makes anything while the tile has no terminal or a pane edit; then it waits,
     * within the catalog bound, until the tile's live catalog lists the window and the tile can
     * take one (a text step or a resnapshot settled). Its completion reveals nothing: the tile
     * stays where it is.
     */
    fun newWindowIn(tile: SavedTile) = run {
        val controller =
            checkNotNull(collection.controller(tile.id)) {
                resources.getString(R.string.desktop_choose_window_offline)
            }
        check(controller.paneEditMode.value == PaneEditMode.NONE) {
            resources.getString(R.string.desktop_choose_window_editing)
        }
        val created = targets.newWindow(collection.checkedHost(tile), tile.sessionSummary(), "")
        val windowId = created.window.id
        withTimeoutOrNull(catalogWaitMillis) {
            combine(
                    listOf(
                        collection.state,
                        controller.state,
                        controller.frame,
                        controller.windows,
                        controller.installed,
                        controller.gridUpdate,
                        controller.windowSwitch,
                        controller.paneEditUpdate,
                        controller.paneEditMode,
                        controller.outputSuspended,
                    ),
                ) {}
                .first { _ ->
                    // On the main dispatcher an emission runs this in place, mid-update: check once
                    // that update has finished.
                    yield()
                    collection.controller(tile.id) !== controller ||
                        (controller.windows.value.any { it.id == windowId } &&
                            controller.canSelectWindow())
                }
        }
        // Closed, or bound to another session (a new terminal), meanwhile.
        check(collection.controller(tile.id) === controller) {
            resources.getString(R.string.desktop_new_window_tile_changed)
        }
        // A refused switch always publishes its reason.
        if (!collection.switchWindow(tile.id, windowId).await()) {
            throw IllegalStateException(
                listOfNotNull(
                        collection.state.value.error,
                        resources.getString(R.string.desktop_new_window_retained),
                    )
                    .joinToString(" "),
            )
        }
        null
    }

    fun newSession(
        host: SavedHost,
        name: String,
        onCreated: () -> Unit,
        replaceTileId: String? = null,
    ) = run {
        val created = targets.newSession(host, name)
        onCreated()
        add(host, created.session, created.window, replaceTileId)
    }

    fun dismissError() {
        mutableState.value = state.value.copy(error = null)
    }

    private suspend fun add(
        host: SavedHost,
        session: SessionSummary,
        window: WindowSummary?,
        replaceTileId: String?,
    ): OpenedTile {
        val identity =
            checkNotNull(session.identity) {
                resources.getString(R.string.desktop_refresh_the_session_list_first)
            }
        val saved =
            checkNotNull(collection.state.value.saved) {
                resources.getString(R.string.desktop_load_the_workspace_first)
            }
        if (replaceTileId != null) {
            // Resolve the listed active window so replacing a tile by tapping a session header
            // rejects another tile's duplicate window before retiring replaceTileId.
            val targetWindow = window ?: session.windowList.firstOrNull { it.active }
            // When an attached owner holds this session, wait for a newly created window to reach
            // its live catalog before attaching the rebound tile's lease to the existing actor.
            if (targetWindow != null) {
                collection.catalogOwner(host, session)?.let { (_, owner) ->
                    withTimeoutOrNull(catalogWaitMillis) {
                        owner.windows.first { listed -> listed.any { it.id == targetWindow.id } }
                    }
                }
            }
            val rebound =
                collection.open(host, session, targetWindow?.id, replaceTileId, targetWindow?.name)
            if (!rebound.await()) throw IllegalStateException(collection.state.value.error)
            return OpenedTile(replaceTileId, reveal = false)
        }
        window
            ?.let { saved.tileFor(host.id, identity, it.id) }
            ?.let {
                return OpenedTile(it.id, reveal = true)
            }
        // An attached session's live window list is the checked catalog. A
        // window created out of band reaches it through that session's events.
        val live = window?.let { listed ->
            collection.catalogOwner(host, session)?.let { Triple(it.first, it.second, listed.id) }
        }
        val opened =
            if (live != null) {
                val (ownerId, owner, windowId) = live
                withTimeoutOrNull(catalogWaitMillis) {
                    owner.windows.first { listed -> listed.any { it.id == windowId } }
                }
                collection.addWindow(ownerId, windowId)
            } else collection.open(host, session, window?.id, windowName = window?.name)
        // A refused command always publishes its reason.
        if (!opened.await()) throw IllegalStateException(collection.state.value.error)
        return OpenedTile(collection.state.value.saved!!.focusedTileId!!, reveal = true)
    }

    /** Runs [action], publishing the tile it returns in [opened]. */
    private fun run(action: suspend () -> OpenedTile?) {
        if (state.value.pending) return
        mutableState.value = State(pending = true)
        scope.launch {
            try {
                val tile = action()
                mutableState.value = State()
                tile?.let { mutableOpened.value = it }
            } catch (error: CancellationException) {
                mutableState.value = State()
                throw error
            } catch (error: Exception) {
                mutableState.value =
                    State(
                        error =
                            error.message ?: resources.getString(R.string.desktop_add_tile_failed),
                    )
            }
        }
    }
}

/** [SavedTile]'s session, as tmux target creation names it. */
private fun SavedTile.sessionSummary() =
    SessionSummary(sessionId, sessionName.orEmpty(), 0u, 0u, "", identity)
