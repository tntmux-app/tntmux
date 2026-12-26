package com.tntmux.core.workspace

import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.TerminalWindow
import com.tntmux.core.connections.TmuxClientSize
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.MAX_SESSION_COLORS
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The workspace as the app's screens use it: the saved collection and its commands, the
 * preferences, the connections' state, and the sign-in links. [CollectionCoordinator] implements
 * it, and keeps the lifecycle calls that only the app's Activity and service make.
 *
 * The commands that return a `Deferred<Boolean>` or a [Job], apart from [exit], run in the
 * workspace's command gate: each waits behind the workspace's other commands and fails during Exit,
 * and one that edits the collection fails until it has loaded. A failure shows in
 * [CollectionState.error]. A `Deferred<Boolean>` completes with whether the command finished before
 * any Exit began.
 */
interface WorkspaceCommands : WorkspaceConfigTransfer {
    /** The saved collection, whether it's loading, its error, and Exit. */
    val state: StateFlow<CollectionState>

    /** The preferences, written through the same command gate. */
    val settings: SettingsRepository

    /** A transient request to locate a tile once the desktop is presented. */
    val reveal: StateFlow<String?>

    /** The saved hosts, which supply connection settings and presentation names. */
    val hostCatalog: Flow<HostCatalog>

    /** The connections: their phase, their sessions, and their error. */
    val connections: StateFlow<WorkspaceState>

    /**
     * Advances whenever the collection admits, replaces, or removes a tile's runtime controller
     * binding (paired with [connections] for workspace-side closes).
     */
    val runtimeVersion: StateFlow<Long>

    /** A held Tailscale login's link, by host. */
    val signIns: StateFlow<Map<SignInHost, String>>

    /** The clock that retrying tiles count down by. */
    fun monotonicNow(): Long

    /** Loads the workspace, as after a failed load; nothing while it's loaded or loading. */
    fun retryLoad()

    /** Turns the workspace's resuming back on, and connects its tiles. */
    fun resume(): Job

    /** [tileId]'s live terminal, while it has one. */
    fun controller(tileId: String): TerminalController?

    /**
     * A new tile for [session] on [host], showing [windowId] (named [windowName]), or in place of
     * [replaceTileId]'s binding. Without [replaceTileId], a target that already has a tile focuses
     * that tile, without touching its connection.
     */
    fun open(
        host: SavedHost,
        session: SessionSummary,
        windowId: ULong? = null,
        replaceTileId: String? = null,
        windowName: String? = null,
    ): Deferred<Boolean>

    /** The windows of [session] on [host], from a live tile of that session; empty without one. */
    fun windowCatalog(host: SavedHost, session: SessionSummary): List<TerminalWindow>

    /** A live tile of exactly this session generation; its window list is the checked catalog. */
    fun catalogOwner(host: SavedHost, session: SessionSummary): Pair<String, TerminalController>?

    /** Asks the desktop to locate [tileId] once it shows. */
    fun requestReveal(tileId: String)

    /** Clears the reveal request for [tileId], once the desktop has located it. */
    fun revealHandled(tileId: String)

    /**
     * A new tile for another window, [windowId], of [sourceId]'s session; a tile that already shows
     * that window is raised instead.
     */
    fun addWindow(sourceId: String, windowId: ULong): Deferred<Boolean>

    /** The user's title prefix for a tile; blank clears it. One acknowledged write. */
    fun setLabel(tileId: String, label: String): Deferred<Boolean>

    /** A tile's own title bar color; blank goes back to its session's or connection's. */
    fun setTileColor(tileId: String, color: String): Deferred<Boolean>

    /**
     * The title bar color of [tileId]'s tmux session, named [session] as its title shows it, for
     * each of its tiles without its own; blank goes back to the connection's. Its tiles remember
     * that name, so offline they find the color too. Once [MAX_SESSION_COLORS] are saved, a removed
     * host's make room.
     */
    fun setSessionColor(tileId: String, session: String, color: String): Deferred<Boolean>

    /**
     * The title bar color of the host with [hostId], for each of its tiles without its own or its
     * session's; blank for none.
     */
    fun setConnectionColor(hostId: String, color: String): Deferred<Boolean>

    /**
     * Sizes of the other clients on a tile's own tmux server, with its host's friendly name. The
     * tile must still match its saved host's connection settings, as for connecting.
     */
    suspend fun clientSizes(tileId: String): Pair<String, List<TmuxClientSize>>

    /** [tile]'s saved host, while it still matches the tile's connection settings. */
    suspend fun checkedHost(tile: SavedTile): SavedHost

    /**
     * Same tile/session; an already-owned linked window focuses its tile without changing either
     * binding.
     */
    fun switchWindow(tileId: String, windowId: ULong): Deferred<Boolean>

    /** [tileId] raised and focused. */
    fun focus(tileId: String): Deferred<Boolean>

    /** Neither a focused tile nor fullscreen. */
    fun clearFocus(): Deferred<Boolean>

    /** Navigation changes presentation only, including while every owner is disconnected. */
    fun navigate(request: NavigationRequest): Deferred<Boolean>

    /** [tileId] at [bounds], optionally saving the desktop's [viewport] in the same write. */
    fun setBounds(
        tileId: String,
        bounds: TileRect,
        viewport: DesktopViewport?,
    ): Deferred<Boolean>

    /**
     * Persist the complete handle result before any grid command; Scale never touches remote
     * sizing.
     */
    fun resizeTile(
        tileId: String,
        expectedBounds: TileRect,
        bounds: TileRect,
        resize: TileGridResize?,
        expectedGrid: TerminalGrid?,
    ): Deferred<Boolean>

    /**
     * Scale mode: a new grid in the same bounds; the text refits, so any size anchor is dropped.
     */
    fun scaleTileGrid(
        tileId: String,
        expectedBounds: TileRect,
        expectedGrid: TerminalGrid,
        grid: TerminalGrid,
    ): Deferred<Boolean>

    /** The desktop's camera, [viewport]; [restoreDesktop] also leaves fullscreen. */
    fun setViewport(
        viewport: DesktopViewport,
        restoreDesktop: Boolean = false,
    ): Deferred<Boolean>

    /** [tileId] in fullscreen; null leaves fullscreen. */
    fun fullscreen(tileId: String?): Deferred<Boolean>

    /**
     * Multiplies fullscreen [tileId]'s temporary text size by [scale], from a quarter to four
     * times.
     */
    fun scaleFullscreen(tileId: String, scale: Float)

    /**
     * The tile menu's Bigger or Smaller text: the fullscreen tile's temporary text, a pinch's step;
     * any other tile's window grid in the same bounds, saved as any grid change is
     * ([TerminalController.stepText]).
     */
    fun stepText(tileId: String, bigger: Boolean)

    /** Closes [tileId]: one save, then its connection. */
    fun closeTile(tileId: String): Deferred<Boolean>

    /** Admission is invalidated synchronously, before any queued disk/native work can finish. */
    fun exit(): Job

    /**
     * [manage] with [name] on its tile, then, once tmux has killed its target, the tiles showing
     * what it ended close: a killed window's, a pane's when it was its window's last, a session's
     * every one. A session's rename moves its title bar color to the new name. Both run on the
     * workspace's scope, so a dialog leaving (a rotation, the desktop hiding) loses neither. Null
     * once done, else why not.
     */
    fun runTmux(manage: TmuxManage, name: String): Deferred<String?>
}
