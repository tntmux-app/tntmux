package com.tntmux.feature.desktop

import android.content.res.Resources
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.TerminalMouseTracking
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.withTileBounds
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.DrawerIcons
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.workspace.CollectionState
import com.tntmux.core.workspace.NavigationRequest
import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.ReconnectTiles
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.TerminalWindowFrame
import com.tntmux.core.workspace.TileReconnector
import com.tntmux.core.workspace.TmuxManage
import com.tntmux.core.workspace.TmuxManageKind
import com.tntmux.core.workspace.WorkspaceCommands
import com.tntmux.core.workspace.WorkspacePhase
import com.tntmux.core.workspace.labelOf
import com.tntmux.core.workspace.lostTarget
import com.tntmux.core.workspace.manage
import com.tntmux.core.workspace.sessionTileIds
import com.tntmux.core.workspace.signInHost
import com.tntmux.core.workspace.tmuxManage
import org.connectbot.terminal.SelectionMode

/** The app's routes that the desktop leaves for: Compose screens over it. */
interface DesktopRoutes {
    /** The host-first Connections list (used by both Add tile and Connections in the drawer). */
    fun connections()

    /** App-wide settings (Settings, About, SSH keys, and key/shortcut editors). */
    fun settings()

    /** A session for [tile], from its host's list (or the hosts, if its host is gone). */
    fun chooseSession(tile: SavedTile)

    /** A host, then a session, for [tile]: the reconnect sheet's Another host…. */
    fun chooseHost(tile: SavedTile) = chooseSession(tile)

    /** The host key settings of the host with [hostId]. */
    fun hostSettings(hostId: String)
}

/** The desktop's part of the drawer, as it decides it each frame. */
internal interface DesktopDrawerHost {
    fun toggleKeyboard()

    fun navigate(request: NavigationRequest)

    fun locate(tileId: String)

    /**
     * Resize panes or Done resizing; Rearrange panes or Done rearranging; and Back leaving either
     * (the focused tile's).
     */
    val resizePanes: () -> Unit
    val rearrangePanes: () -> Unit
    val endPaneEdit: () -> Unit
}

/** What the drawer offers, which [DesktopView] decides each frame. */
internal data class DrawerModel(
    val editable: Boolean = false,
    val keyboardRequested: Boolean = false,
    /** The soft keyboard could open for the focused tile. */
    val keyboardAvailable: Boolean = false,
    /** No navigation is saving. */
    private val navigation: Boolean = true,
    /** The tile Locate shows (the focused one, outside fullscreen). */
    val locate: String? = null,
    val labels: Map<String, String> = emptyMap(),
    /**
     * Each tile's host's friendly name as its chip shows it beside the title: empty where the title
     * is the host's.
     */
    val hosts: Map<String, String> = emptyMap(),
    /**
     * The focused tile's pane edit, and whether resizing or rearranging could start (or end) now.
     */
    val paneMode: PaneEditMode = PaneEditMode.NONE,
    val canResize: Boolean = false,
    val canRearrange: Boolean = false,
    /** The focused tile is connected (live), and how many panes it shows. */
    val focusLive: Boolean = false,
    val focusPanes: Int = 0,
    /** Whether the focused tile's pane taking keys is in one of tmux's own modes. */
    val inTmuxMode: Boolean = false,
) {
    /** The window steps (and Locate) act: nothing is exiting, and no navigation is saving. */
    val steps: Boolean
        get() = editable && navigation
}

/**
 * A pane edit's row of buttons ([DividerControls] or [PaneSwapControls]) at ([left], [top]) on the
 * desktop, [width] wide, for [tileId]'s [frame] in [mode]. It holds the [divider] picked, the panes
 * picked for a swap ([source] and [destination]), whether an edit is [pending], and the panes'
 * [titles].
 */
internal data class PaneEditBarAt(
    private val tileId: String,
    val left: Int,
    val top: Int,
    val width: Int,
    val mode: PaneEditMode,
    val frame: TerminalWindowFrame,
    val divider: UInt?,
    val source: ULong?,
    val destination: ULong?,
    val pending: Boolean,
    val titles: Map<ULong, String>,
)

/** What a pane edit's buttons do: pick a divider, move it, pick panes, and swap them. */
internal class DesktopPaneEdits(
    val selectDivider: (UInt) -> Unit,
    val resizeDivider: (UInt, Int) -> Unit,
    val chooseSwap: (ULong?, ULong?) -> Unit,
    val swap: (ULong, ULong) -> Unit,
    val rowHeight: (Int) -> Unit,
)

/** A selection's toolbar at ([left], [top]) on the desktop, for [tileId]'s selection in [mode]. */
internal data class SelectionBarAt(
    private val tileId: String,
    val left: Int,
    val top: Int,
    val mode: SelectionMode,
    val canPaste: Boolean = true,
)

/** What the selection's toolbar does (termlib's Terminal's buttons and menu). */
internal interface DesktopSelectionHost {
    fun copy()

    fun paste()

    fun selectAll()

    fun selectAllVisible()

    fun share()

    fun cycleMode()
}

/**
 * A tile menu open under its title's chip at [anchor], the chip's place on the desktop in pixels;
 * [host] names its windows.
 */
internal data class TileMenuAt(
    val tileId: String,
    val title: String,
    val anchor: PixelRect,
    val host: String,
)

/**
 * A tile's trust [prompt] for its host's key, and its answers: [accept] trusts and pins the key,
 * and [cancel] ends the connection with no key pinned. Answers made of one terminal's bound
 * functions are equal from frame to frame, so the dialog doesn't redraw for an unchanged prompt.
 */
internal data class TrustRequest(
    val prompt: TerminalUiState.TrustPrompt,
    val accept: () -> Unit,
    val cancel: () -> Unit,
)

/**
 * The desktop's popups: the drawer, the extra-keys editor, the tile menu, its dialogs, and a tile's
 * host key prompt. They are Compose views, shown over the desktop only while one is open. The
 * desktop writes what they show, their own closes write back, and the desktop follows them. Main
 * thread.
 */
@Stable
internal class DesktopPopups(
    /** A tile menu's New window: a new tmux window in that tile's session, shown in the tile. */
    val newWindow: (String) -> Unit,
    /** A tile menu's Commands…: the palette, for that tile, focused first. */
    val commands: (String) -> Unit,
    /**
     * The reconnect sheet for a tile (its body's Reconnect… or Choose session, its menu's, or an
     * Open tiles row's).
     */
    val chooseTarget: (String) -> Unit,
    /** A link prompt's Open (the browser) and Copy (the desktop's clipboard). */
    val openLink: (String) -> Unit,
    val copyLink: (String) -> Unit,
    val runAction: (BindingAction) -> Unit,
    /** One-shot native text selection on a mouse-tracking tile. */
    val selectText: (String) -> Unit = {},
) {
    /** Whether the desktop itself is on screen; gates desktop-owned Back handlers. */
    var desktopShown by mutableStateOf(true)
    val drawer = WorkspaceDrawerState()
    var keyEditor by mutableStateOf(false)
    var labeling by mutableStateOf<String?>(null)
    /** The tile whose title bar color dialog shows, and its close. */
    var coloring by mutableStateOf<String?>(null)
    val closeColoring = { coloring = null }
    /**
     * The tile whose Program… dialog shows (docs/program-plugins.md, "Detection, overrides, and the
     * title bar"), and its close.
     */
    var programming by mutableStateOf<String?>(null)
    val closeProgramming = { programming = null }
    /** The pane [programming]'s dialog is for, while its terminal shows one that takes keys. */
    var program by mutableStateOf<ProgramPane?>(null)
    /**
     * A tile menu's edit that renames or ends tmux's window, pane, or session, while its dialog
     * shows.
     */
    var manage by mutableStateOf<TmuxManage?>(null)
    val closeManage = { manage = null }
    /**
     * The command palette, while it shows, and how its chosen action runs (the desktop's
     * runAction).
     */
    var palette by mutableStateOf(false)
    val closePalette = { palette = false }
    private var menuGeneration = 0L
    private var menuEntry by mutableStateOf<Pair<TileMenuAt, Long>?>(null)
    var menu: TileMenuAt?
        get() = menuEntry?.first
        set(value) {
            menuEntry = value?.let { it to ++menuGeneration }
        }

    internal val currentMenuEntry: Pair<TileMenuAt, Long>?
        get() = menuEntry

    /**
     * The tile whose reconnect sheet shows (as its TileReconnector says), and what it reads of
     * every tile, set while it shows.
     */
    var reconnecting by mutableStateOf<String?>(null)
    var reconnectTiles by mutableStateOf(ReconnectTiles())
    var model by mutableStateOf(DrawerModel())
    /** A selection's toolbar, while one shows and no finger extends it. */
    var selection by mutableStateOf<SelectionBarAt?>(null)
    /** The focused tile's pane edit's buttons, while its panes are being resized or rearranged. */
    var paneEdit by mutableStateOf<PaneEditBarAt?>(null)
    /** A tile's trust prompt for its host's key, while one shows, and its answers. */
    var trust by mutableStateOf<TrustRequest?>(null)
    /** A terminal's link (OSC 8) while its prompt shows. */
    var link by mutableStateOf<String?>(null)

    /**
     * Shows the prompt to open or copy an OSC 8 link's [url]. Returns false when there's no link.
     */
    fun showLink(url: String?): Boolean {
        link = url ?: return false
        return true
    }

    val closeLink = { link = null }

    /** Whether anything shows over the desktop. */
    val open: Boolean
        get() = over || selection != null || paneEdit != null

    /**
     * Whether anything shows over the desktop besides the focused tile's own bars (its selection's
     * and its pane edit's, which leave the rest of the desktop to touch, and hide while a finger is
     * down).
     */
    val over: Boolean
        get() =
            covering ||
                drawer.claimed ||
                drawer.open ||
                labeling != null ||
                manage != null ||
                palette ||
                coloring != null ||
                programming != null ||
                menu != null ||
                trust != null ||
                link != null ||
                reconnecting != null

    /**
     * Whether an editor covers the desktop. While one does, the desktop's terminals take no input.
     */
    val covering: Boolean
        get() = keyEditor

    /** Closes everything (an exit, the desktop hiding). */
    fun closeAll() {
        trust = null
        drawer.open = false
        keyEditor = false
        labeling = null
        coloring = null
        programming = null
        program = null
        manage = null
        palette = false
        menu = null
        link = null
        reconnecting = null
    }
}

/**
 * The popups' Compose content, over the desktop. With no saved workspace, it's the workspace's
 * loading or unavailable screen, with `Exit` and `Retry loading workspace`.
 */
@Composable
internal fun DesktopPopupsContent(
    owner: WorkspaceCommands,
    popups: DesktopPopups,
    host: DesktopDrawerHost,
    routes: DesktopRoutes,
    selection: DesktopSelectionHost,
    edits: DesktopPaneEdits,
    reconnector: TileReconnector,
    panels: DesktopPanels,
) {
    val state by owner.state.collectAsState()
    val preferences = owner.settings.state.collectAsState().value.preferences
    val saved = state.saved?.withTileBounds()
    if (saved == null) {
        Surface(Modifier.fillMaxSize()) {
            Column {
                Row(
                    Modifier.fillMaxWidth().height(48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.desktop_workspace),
                        Modifier.weight(1f).padding(horizontal = 12.dp),
                    )
                    TextButton(onClick = { owner.exit() }) {
                        Text(
                            if (state.exiting) stringResource(R.string.desktop_retry_exit)
                            else stringResource(R.string.desktop_exit),
                        )
                    }
                }
                state.error?.let { Text(it) }
                Text(
                    if (state.loading) stringResource(R.string.desktop_loading_workspace)
                    else stringResource(R.string.desktop_workspace_unavailable),
                )
                Button(onClick = owner::retryLoad, enabled = !state.loading) {
                    Text(stringResource(R.string.desktop_retry_loading_workspace))
                }
            }
        }
        return
    }
    val model = popups.model
    // Back leaves a pane edit while it shows on the desktop. The drawer's Back handler, composed
    // later, comes first. Both stay off while a navigation route hides the desktop.
    BackHandler(enabled = popups.desktopShown && popups.paneEdit != null, onBack = host.endPaneEdit)
    WorkspaceDrawer(
        popups.drawer,
        LocalResources.current.drawerContent(
            saved,
            model,
            state.exiting,
            owner,
            popups,
            host,
            routes,
        ),
        window = { WindowStepper(saved, model.steps, host::navigate, model.labels) },
        openTiles = { DrawerOpenTiles(saved, state, owner, popups, host) },
        backEnabled = popups.desktopShown,
    )
    if (popups.keyEditor) panels.extraKeys(owner.settings, preferences) { popups.keyEditor = false }
    popups.currentMenuEntry?.let { (menu, id) -> key(id) { TileMenu(owner, popups, menu) } }
    popups.labeling?.let { id ->
        TileLabelDialog(owner, id, saved.labelOf(id)) { popups.labeling = null }
    }
    popups.coloring?.let { id -> BarColorDialog(owner, saved, id, popups.closeColoring) }
    popups.programming?.let { id ->
        ProgramDialog(
            popups.program,
            owner.controller(id)?.programs?.plugins.orEmpty(),
            preferences,
            popups.closeProgramming,
        )
    }
    popups.manage?.let { manage ->
        TmuxManageDialog(
            owner,
            manage,
            saved.sessionTileIds(manage.tileId).size,
            popups.closeManage,
        )
    }
    // (A tile's commands only while it takes keys, as its menu's.)
    if (popups.palette)
        CommandPalette(
            preferences.keyBindings,
            model.keyboardAvailable,
            inTmuxMode = model.inTmuxMode,
            onCommand = paletteCommand(owner, popups),
            onDismiss = popups.closePalette,
        )
    DesktopReconnectSheet(owner, reconnector, routes, saved, popups.reconnectTiles, panels.trust)
    popups.trust?.let { panels.trust.firstContact(it.prompt.dialogState, it.accept, it.cancel) }
    popups.link?.let { url -> LinkPrompt(url, popups.openLink, popups.copyLink, popups.closeLink) }
    popups.selection?.let { bar -> SelectionBar(bar, selection) }
    popups.paneEdit?.let { bar -> PaneEditBar(bar, edits) }
}

/**
 * Composes the drawer's Open tiles section only while the drawer is open or peeking, so normal
 * desktop frames never collect host catalog, sign-in, or per-tile connection states.
 */
@Composable
private fun DrawerOpenTiles(
    saved: SavedCollection,
    state: CollectionState,
    owner: WorkspaceCommands,
    popups: DesktopPopups,
    host: DesktopDrawerHost,
) {
    if (saved.tiles.isEmpty()) return
    val workspace by owner.connections.collectAsState()
    val catalog by owner.hostCatalog.collectAsState<HostCatalog, HostCatalog?>(null)
    val names = workspaceNames(owner, saved)
    val links = owner.signIns.collectAsState().value
    val resources = LocalResources.current
    val statuses =
        saved.tiles.associate { tile ->
            key(tile.id) {
                val controller = owner.controller(tile.id)
                tile.id to
                    resources.tileStatus(
                        controller?.state?.collectAsState()?.value,
                        state.attention[tile.id],
                        workspace.phase == WorkspacePhase.STOPPING,
                        controller?.let { links[it.signInHost] },
                    )
            }
        }
    val rows =
        resources.openTileRows(
            saved,
            catalog?.hosts?.associateBy { it.id },
            names.mapValues { it.value.label },
            statuses,
        )
    OpenTilesDrawerSection(
        rows = rows,
        editable = !state.exiting,
        onLocate = { row ->
            popups.drawer.open = false
            host.locate(row.tile.id)
        },
        onFullscreen = { row ->
            popups.drawer.open = false
            owner.fullscreen(row.tile.id)
        },
        onChooseSession = { row ->
            popups.drawer.open = false
            popups.chooseTarget(row.tile.id)
        },
        onLabel = { row ->
            popups.drawer.open = false
            popups.labeling = row.tile.id
        },
        onColor = { row ->
            popups.drawer.open = false
            popups.coloring = row.tile.id
        },
        onClose = { row -> owner.closeTile(row.tile.id) },
    )
}

/**
 * What the drawer offers: Add tile, conditional Resume when exited or exiting, the focused tile's
 * section, the workspace's actions, and Exit. Built apart from composition, so its callbacks are
 * plain lambdas rather than memoized ones.
 */
internal fun Resources.drawerContent(
    saved: SavedCollection,
    model: DrawerModel,
    exiting: Boolean,
    owner: WorkspaceCommands,
    popups: DesktopPopups,
    host: DesktopDrawerHost,
    routes: DesktopRoutes,
) =
    DrawerContent(
        add =
            DrawerAction(
                getString(R.string.desktop_add_tile),
                DrawerIcons.Add,
                model.editable,
                onClick = routes::connections,
            ),
        focus = drawerFocus(saved, model, host) { owner.clearFocus() },
        workspace =
            listOf(
                DrawerAction(
                    getString(R.string.desktop_connections),
                    DrawerIcons.Connections,
                    true,
                    onClick = routes::connections,
                ),
                DrawerAction(
                    getString(UiR.string.settings),
                    DrawerIcons.Settings,
                    true,
                    onClick = routes::settings,
                ),
            ),
        exit =
            DrawerAction(
                if (exiting) getString(R.string.desktop_retry_exit)
                else getString(R.string.desktop_exit),
                DrawerIcons.Exit,
                true,
                detail = getString(R.string.desktop_exit_detail),
            ) {
                owner.exit()
            },
        resume =
            if (exiting || !saved.autoResume) {
                DrawerResume(
                    status =
                        if (exiting) getString(R.string.desktop_disconnecting_finish_exit)
                        else getString(R.string.desktop_exited_resume_to_reconnect),
                    label = getString(R.string.desktop_resume),
                    enabled = !exiting,
                    onClick = { owner.resume() },
                )
            } else {
                null
            },
    )

/**
 * The focused tile in the drawer, and what it can do now: `Locate` (outside fullscreen), the
 * keyboard, its pane edits when it shows more than one pane (or one is under way), and `Clear
 * focus`. An action it can't take says why, when the reason lasts. Null when nothing is focused.
 */
internal fun Resources.drawerFocus(
    saved: SavedCollection,
    model: DrawerModel,
    host: DesktopDrawerHost,
    clearFocus: () -> Unit,
): DrawerFocus? {
    val tile = saved.tiles.firstOrNull { it.id == saved.focusedTileId } ?: return null
    fun why(enabled: Boolean) =
        when {
            enabled -> null
            !model.focusLive -> getString(R.string.desktop_not_connected)
            model.paneMode != PaneEditMode.NONE -> getString(R.string.desktop_finish_edit_first)
            else -> null
        }
    val keyboard = model.keyboardRequested || model.keyboardAvailable
    // As its chip names it: its title, then its host's friendly name unless the title already is (a
    // renamed host's too).
    val title =
        model.labels[tile.id]?.takeIf { it.isNotBlank() }
            ?: model.hosts[tile.id]?.takeIf(String::isNotBlank)
            ?: getString(R.string.desktop_saved_host)
    return DrawerFocus(
        title,
        model.hosts[tile.id].orEmpty().takeUnless { it == title }.orEmpty(),
        buildList {
            model.locate?.let { id ->
                add(
                    DrawerAction(
                        getString(R.string.desktop_locate),
                        DrawerIcons.Locate,
                        model.steps,
                        description = getString(R.string.desktop_locate_focused_window),
                    ) {
                        host.locate(id)
                    },
                )
            }
            add(
                DrawerAction(
                    if (model.keyboardRequested) getString(R.string.desktop_hide_keyboard)
                    else getString(R.string.desktop_show_keyboard),
                    DrawerIcons.Keyboard,
                    keyboard,
                    detail = why(keyboard),
                    onClick = host::toggleKeyboard,
                ),
            )
            if (model.focusPanes >= 2 || model.paneMode != PaneEditMode.NONE) {
                add(
                    DrawerAction(
                        if (model.paneMode == PaneEditMode.RESIZE)
                            getString(R.string.desktop_done_resizing)
                        else getString(R.string.desktop_resize_panes),
                        DrawerIcons.ResizePanes,
                        model.canResize,
                        detail = why(model.canResize),
                        onClick = host.resizePanes,
                    ),
                )
                add(
                    DrawerAction(
                        if (model.paneMode == PaneEditMode.REARRANGE)
                            getString(R.string.desktop_done_rearranging)
                        else getString(R.string.desktop_rearrange_panes),
                        DrawerIcons.RearrangePanes,
                        model.canRearrange,
                        detail = why(model.canRearrange),
                        onClick = host.rearrangePanes,
                    ),
                )
            }
            add(
                DrawerAction(
                    getString(R.string.desktop_clear_focus),
                    DrawerIcons.ClearFocus,
                    model.editable,
                ) {
                    clearFocus()
                },
            )
        },
    )
}

/**
 * A terminal's link (OSC 8), tapped: its URL first, which its text needn't show, to open in the
 * browser (a web link only) or copy. Either closes it. One too long to show whole (a program's can
 * be a megabyte, which would stall laying it out) shows its start, and only copies: what opens is
 * always what shows.
 */
@Composable
internal fun LinkPrompt(
    url: String,
    open: (String) -> Unit,
    copy: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val whole = url.length <= LINK_SHOWN_CHARS
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.desktop_open_link)) },
        text = {
            Text(
                if (whole) url
                else stringResource(R.string.desktop_truncated_url, url.take(LINK_SHOWN_CHARS)),
                Modifier.heightIn(max = 240.dp)
                    .verticalScroll(rememberScrollState())
                    .testTag("Link URL"),
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onDismiss()
                    open(url)
                },
                enabled = whole && url.isWebLink(),
            ) {
                Text(stringResource(R.string.desktop_open))
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDismiss) { Text(stringResource(UiR.string.cancel)) }
                TextButton(
                    onClick = {
                        onDismiss()
                        copy(url)
                    },
                ) {
                    Text(stringResource(UiR.string.copy))
                }
            }
        },
    )
}

// The most of a link's URL its prompt shows.
private const val LINK_SHOWN_CHARS = 4_096

/**
 * Whether a link is the web's (http or https): only those open, as a program's others (file:,
 * intent:) aren't the phone's.
 */
internal fun String.isWebLink(): Boolean =
    startsWith("https://", ignoreCase = true) || startsWith("http://", ignoreCase = true)

/**
 * termlib's selection toolbar: `Copy`, `Paste`, and `⋮` (`Select All`, `Select All Visible`,
 * `Share`, `Paste`, and the mode, which cycles and keeps the menu open), white buttons 48 dp
 * square, 8 dp apart.
 */
@Composable
private fun SelectionBar(bar: SelectionBarAt, host: DesktopSelectionHost) {
    var more by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    Row(
        Modifier.offset(with(density) { bar.left.toDp() }, with(density) { bar.top.toDp() }),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SelectionButton(
            stringResource(UiR.string.copy),
            stringResource(UiR.string.copy),
            host::copy,
        )
        if (bar.canPaste) {
            SelectionButton(
                stringResource(R.string.desktop_paste),
                stringResource(R.string.desktop_paste),
                host::paste,
            )
        }
        Box {
            SelectionButton(
                stringResource(R.string.desktop_more_symbol),
                stringResource(R.string.desktop_more_options),
            ) {
                more = true
            }
            DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.desktop_select_all)) },
                    onClick = {
                        more = false
                        host.selectAll()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.desktop_select_all_visible)) },
                    onClick = {
                        more = false
                        host.selectAllVisible()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.desktop_share)) },
                    onClick = {
                        more = false
                        host.share()
                    },
                )
                if (bar.canPaste) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.desktop_paste)) },
                        onClick = {
                            more = false
                            host.paste()
                        },
                    )
                }
                DropdownMenuItem(
                    text = {
                        Text(
                            when (bar.mode) {
                                SelectionMode.CHARACTER ->
                                    stringResource(R.string.desktop_mode_character)
                                SelectionMode.WORD -> stringResource(R.string.desktop_mode_word)
                                else -> stringResource(R.string.desktop_mode_line)
                            },
                        )
                    },
                    onClick = host::cycleMode,
                )
            }
        }
    }
}

@Composable
private fun SelectionButton(label: String, description: String, onClick: () -> Unit) {
    FloatingActionButton(
        onClick = onClick,
        modifier = Modifier.size(48.dp).semantics { contentDescription = description },
        // White in both themes: they float over the terminal, which is dark in both.
        containerColor = Color.White,
        contentColor = Color.Black,
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

private const val TILE_MENU_VERTICAL_MARGIN_DP = 96
private const val MIN_TILE_MENU_HEIGHT_DP = 160

/** Suppresses focus or click BringIntoView scroll jumps while keeping manual touch scrolling. */
internal object NoAutoScrollBringIntoViewSpec : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
        0f
}

/** Clamps [anchor] to the visible portion inside a [viewportWidth]×[viewportHeight] container. */
internal fun clampTileMenuAnchor(
    anchor: PixelRect,
    viewportWidth: Int,
    viewportHeight: Int,
): PixelRect {
    val maxW = viewportWidth.coerceAtLeast(0)
    val maxH = viewportHeight.coerceAtLeast(0)
    val left = anchor.left.coerceIn(0, maxW)
    val top = anchor.top.coerceIn(0, maxH)
    val right = (anchor.left + anchor.width).coerceIn(left, maxW)
    val bottom = (anchor.top + anchor.height).coerceIn(top, maxH)
    return PixelRect(left, top, right - left, bottom - top)
}

/** Bounds the tile menu's max height inside [windowHeight] (or [fallbackHeight] if zero). */
internal fun maxTileMenuHeight(windowHeight: Dp, fallbackHeight: Dp = windowHeight): Dp {
    val viewportHeight = if (windowHeight > 0.dp) windowHeight else fallbackHeight
    return (viewportHeight - TILE_MENU_VERTICAL_MARGIN_DP.dp).coerceAtLeast(
        minOf(MIN_TILE_MENU_HEIGHT_DP.dp, viewportHeight),
    )
}

/**
 * Whether [paneId] in [frame] currently has mouse reporting active (false when offline, missing a
 * frame/pane, or tracking is [TerminalMouseTracking.OFF]).
 */
internal fun isPaneMouseTracking(frame: TerminalWindowFrame?, paneId: ULong?): Boolean {
    if (frame == null || paneId == null) return false
    val pane = frame.panes.firstOrNull { it.snapshot.id == paneId } ?: return false
    return pane.engine.mouseScrollState.mode.tracking != TerminalMouseTracking.OFF
}

/**
 * The title chip's menu, as WindowTitleBar's: the session's windows, New window, Commands…, Select
 * text (while mouse tracking is active), Bigger and Smaller text, Label tile…, Title bar color…,
 * tmux's renames and kills, Close tile.
 */
@Composable
private fun TileMenu(owner: WorkspaceCommands, popups: DesktopPopups, menu: TileMenuAt) {
    TileMenuPopup(owner, popups, menu, rememberScrollState())
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TileMenuPopup(
    owner: WorkspaceCommands,
    popups: DesktopPopups,
    menu: TileMenuAt,
    scrollState: ScrollState,
) {
    val controller = owner.controller(menu.tileId)
    val windows = controller?.windows?.collectAsState()?.value.orEmpty()
    val current = controller?.binding?.collectAsState()?.value?.windowId
    val switching = controller?.windowSwitch?.collectAsState()?.value?.pending == true
    val shown = controller?.state?.collectAsState()?.value
    val frame = controller?.frame?.collectAsState()?.value
    val panes = controller?.programs?.panes?.collectAsState()?.value
    val pinned = if (controller != null) controller.windowPinned.collectAsState().value else false
    val fullscreen = owner.state.collectAsState().value.saved?.fullscreenTileId == menu.tileId
    val live = shown is TerminalUiState.Live
    val activePaneId = (shown as? TerminalUiState.Live)?.paneId
    val inTmuxMode = activePaneId?.let { panes?.facts?.get(it)?.inMode } == true
    val mouseTracking = live && isPaneMouseTracking(frame, activePaneId)
    val density = LocalDensity.current
    val inputMode = LocalInputModeManager.current
    val windowHeight = with(density) { LocalWindowInfo.current.containerSize.height.toDp() }
    val defaultBringIntoView = LocalBringIntoViewSpec.current
    val bringIntoViewSpec =
        if (inputMode.inputMode == InputMode.Touch) NoAutoScrollBringIntoViewSpec
        else defaultBringIntoView
    val close = { popups.menu = null }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val anchor = clampTileMenuAnchor(menu.anchor, constraints.maxWidth, constraints.maxHeight)
        val maxMenuHeight = maxTileMenuHeight(windowHeight, maxHeight)
        Box(
            Modifier.offset { IntOffset(anchor.left, anchor.top) }
                .size(
                    with(density) { anchor.width.toDp() },
                    with(density) { anchor.height.toDp() },
                ),
        ) {
            CompositionLocalProvider(LocalBringIntoViewSpec provides bringIntoViewSpec) {
                DropdownMenu(
                    expanded = true,
                    onDismissRequest = close,
                    modifier = Modifier.heightIn(max = maxMenuHeight),
                    scrollState = scrollState,
                ) {
                    // An offline tile's windows are the last ones listed, maybe long gone: it lists
                    // none until it's live again.
                    TileMenuItems(
                        menu.tileId,
                        menu.title,
                        if (live) windows else emptyList(),
                        current,
                        menu.host,
                        live && !switching,
                        close,
                        { owner.switchWindow(menu.tileId, it) },
                        { popups.newWindow(menu.tileId) },
                        { popups.commands(menu.tileId) },
                        { owner.stepText(menu.tileId, it) },
                        { popups.labeling = menu.tileId },
                        manageFrom(owner, popups, menu.tileId),
                        { owner.closeTile(menu.tileId) },
                        // Commands… also waits out the focused tile's pane edit, when the palette
                        // would have nothing of the tile's to list.
                        popups.model.paneMode == PaneEditMode.NONE,
                        // A tile whose target has gone reconnects first.
                        reconnectFrom(popups, menu.tileId).takeIf { shown.lostTarget != null },
                        // Program… while there is a pane whose program to choose
                        // (docs/program-plugins.md, "Detection, overrides, and the title bar").
                        onColor = colorFrom(popups, menu.tileId),
                        onProgram = programFrom(popups, menu.tileId, controller).takeIf { live },
                        onExitTmuxMode =
                            controller
                                ?.let { c -> { c.exitPaneMode() } }
                                ?.takeIf { live && inTmuxMode },
                        onSelectText = { popups.selectText(menu.tileId) }.takeIf { mouseTracking },
                        windowPinned = pinned,
                        onToggleWindowSizing =
                            if (controller != null && live && !fullscreen) {
                                {
                                    if (pinned) controller.followWindowSize()
                                    else controller.fitToTile()
                                }
                            } else null,
                    )
                }
            }
        }
    }
}

private fun reconnectFrom(popups: DesktopPopups, tileId: String): () -> Unit = {
    popups.chooseTarget(tileId)
}

private fun colorFrom(popups: DesktopPopups, tileId: String): () -> Unit = {
    popups.coloring = tileId
}

private fun programFrom(
    popups: DesktopPopups,
    tileId: String,
    controller: TerminalController?,
): () -> Unit = {
    popups.programming = tileId
    // The dialog shows its pane at once; each frame of the desktop then keeps it current.
    popups.program = controller?.programPane()
}

/**
 * A palette command: a bound action on the desktop, or an edit that renames or ends the focused
 * tile's window, pane, or session.
 */
internal fun paletteCommand(
    owner: WorkspaceCommands,
    popups: DesktopPopups,
): (PaletteCommand) -> Unit = { command ->
    popups.palette = false
    when (command) {
        is PaletteCommand.Action -> popups.runAction(command.action)
        is PaletteCommand.Manage ->
            owner.state.value.saved?.focusedTileId?.let { id ->
                popups.manage = tmuxManage(id, command.kind, owner.controller(id))
            }
        PaletteCommand.ExitTmuxMode ->
            owner.state.value.saved?.focusedTileId?.let { id ->
                owner.controller(id)?.exitPaneMode()
            }
    }
}

/**
 * The menu's edit that renames or ends the window and pane its tile shows now, named as tmux names
 * them.
 */
private fun manageFrom(
    owner: WorkspaceCommands,
    popups: DesktopPopups,
    tileId: String,
): (TmuxManageKind) -> Unit = { kind ->
    popups.manage = tmuxManage(tileId, kind, owner.controller(tileId))
}

/**
 * A pane edit's buttons, in a row over the top of its tile's content, with the terminal below the
 * row: the dividers and their steps, or the panes to swap and Swap.
 */
@Composable
private fun PaneEditBar(bar: PaneEditBarAt, edits: DesktopPaneEdits) {
    val density = LocalDensity.current
    Surface(
        Modifier.offset(with(density) { bar.left.toDp() }, with(density) { bar.top.toDp() })
            .width(with(density) { bar.width.toDp() })
            .onSizeChanged { edits.rowHeight(it.height) },
    ) {
        if (bar.mode == PaneEditMode.RESIZE)
            DividerControls(
                bar.frame,
                bar.divider,
                bar.pending,
                edits.selectDivider,
                edits.resizeDivider,
            )
        else
            PaneSwapControls(
                bar.frame,
                bar.source,
                bar.destination,
                bar.pending,
                edits.chooseSwap,
                edits.swap,
                bar.titles,
            )
    }
}
