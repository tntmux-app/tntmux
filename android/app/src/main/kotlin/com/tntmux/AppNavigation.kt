package com.tntmux

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.connections.windowLabels
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.ui.RouteScaffold
import com.tntmux.core.ui.described
import com.tntmux.core.ui.localized
import com.tntmux.core.ui.openWebLink
import com.tntmux.core.workspace.SettingsRepository
import com.tntmux.core.workspace.SignInHost
import com.tntmux.core.workspace.TerminalService
import com.tntmux.core.workspace.WorkspaceCommands
import com.tntmux.core.workspace.WorkspacePhase
import com.tntmux.core.workspace.signInHost
import com.tntmux.diagnostics.DiagnosticSetupDetails
import com.tntmux.diagnostics.EnergyRecorder
import com.tntmux.diagnostics.SentryUploadResult
import com.tntmux.diagnostics.SupportDiagnostics
import com.tntmux.feature.desktop.OpenedTile
import com.tntmux.feature.desktop.TilePicker
import com.tntmux.feature.hostkeys.HostPinsScreen
import com.tntmux.feature.hosts.HostEdit
import com.tntmux.feature.hosts.HostsScreen
import com.tntmux.feature.hosts.HostsUiState
import com.tntmux.feature.hosts.HostsViewModel
import com.tntmux.feature.keys.SshKeysScreen
import com.tntmux.feature.keys.SshKeysViewModel
import com.tntmux.feature.sessions.R as SessionsR
import com.tntmux.feature.sessions.SessionListScreen
import com.tntmux.feature.sessions.SessionListViewModel
import com.tntmux.feature.settings.AboutDocumentKind
import com.tntmux.feature.settings.AboutDocumentScreen
import com.tntmux.feature.settings.AboutScreen
import com.tntmux.feature.settings.BugReportScreen
import com.tntmux.feature.settings.ConfigTransferUiState
import com.tntmux.feature.settings.CrashSendStatus
import com.tntmux.feature.settings.ExtraKeysEditor
import com.tntmux.feature.settings.KeyShortcutsEditor
import com.tntmux.feature.settings.R as SettingsR
import com.tntmux.feature.settings.SupportScreen
import com.tntmux.feature.settings.WorkspaceSettingsScreen
import com.tntmux.feature.settings.aboutDocumentParagraphs
import com.tntmux.feature.settings.title
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/** Every route on the app's Navigation 3 back stack. */
@Serializable sealed interface AppRoute : NavKey

@Serializable data object CollectionRoute : AppRoute

/** Saved hosts: add/edit hosts and tap one to list or start its tmux sessions. */
@Serializable data object ConnectionsRoute : AppRoute

/** The host editor for [hostId], over the host list; closing it goes back. */
@Serializable data class EditHostRoute(val hostId: String) : AppRoute

@Serializable data class TileRoute(val tileId: String) : AppRoute

@Serializable data class ChooseHostRoute(val tileId: String) : AppRoute

@Serializable
data class SessionsRoute(
    val hostId: String,
    val replaceTileId: String? = null,
) : AppRoute

@Serializable
data class HostPinsRoute(
    val hostId: String,
) : AppRoute

/** App-wide workspace preferences. */
@Serializable data object SettingsRoute : AppRoute

/** Diagnostics copy, bug-report export, and recent local crash reports. */
@Serializable data object SupportRoute : AppRoute

/** App version, license, source code, and third-party notices. */
@Serializable data object AboutRoute : AppRoute

/** Packaged plain-text legal document opened from [AboutRoute]. */
@Serializable data class AboutDocumentRoute(val document: AboutDocumentKind) : AppRoute

/**
 * Actionable bug-report or crash-report preview and export opened from [SupportRoute] or launch.
 */
@Serializable data class BugReportRoute(val crashId: String? = null) : AppRoute

/** The app's SSH keys: this phone's own and the imported ones. */
@Serializable data object SshKeysRoute : AppRoute

/**
 * A route that the desktop asks for, such as Connections, Settings, a session for a tile, or a
 * host's pinned host keys.
 */
sealed interface DesktopRequest {
    data object Connections : DesktopRequest

    data object Settings : DesktopRequest

    data class ChooseSession(val tile: SavedTile) : DesktopRequest

    /** Another host for [tile]: the reconnect sheet's Another host…. */
    data class ChooseHost(val tile: SavedTile) : DesktopRequest

    data class HostSettings(val hostId: String) : DesktopRequest

    /** Opens a captured crash report bundled with Tier 1 diagnostics. */
    data class CrashReport(val crashId: String) : DesktopRequest
}

/** Portable stack policy; Compose owns persistence/presentation, not these decisions. */
internal fun popChildRoute(backStack: MutableList<NavKey>) {
    if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
}

internal fun pushDistinctRoute(backStack: MutableList<NavKey>, route: NavKey) {
    if (backStack.lastOrNull() != route) backStack.add(route)
}

/** One desktop entry/presenter, including notification and upgraded saved-stack entry. */
internal fun returnToCollection(backStack: MutableList<NavKey>) {
    backStack.clear()
    backStack.add(CollectionRoute)
}

/** Routes each of the desktop's [requests] through [route]. The requests never end. */
private fun routeRequests(
    requests: Flow<DesktopRequest>,
    route: (DesktopRequest) -> Unit,
): suspend CoroutineScope.() -> Unit = { requests.collect { route(it) } }

/** The session lists in the entry store of [owner], one per host, built by [factory]. */
private fun sessionViewModels(
    owner: ViewModelStoreOwner,
    factory: (SavedHost) -> ViewModelProvider.Factory,
): (SavedHost) -> SessionListViewModel = { host ->
    ViewModelProvider(owner, factory(host))["sessions:${host.id}", SessionListViewModel::class.java]
}

/**
 * Reveal the chosen tile when needed and return to the one desktop route, unless the user already
 * left the host's sessions screen.
 */
private fun pickerOpened(
    collection: WorkspaceCommands,
    backStack: MutableList<NavKey>,
    opened: OpenedTile,
    onReturnToDesktop: () -> Unit,
    onOpened: () -> Unit,
) {
    if (opened.reveal) collection.requestReveal(opened.tileId)
    if (backStack.lastOrNull() is SessionsRoute) {
        onReturnToDesktop()
        onOpened()
    }
}

/** The windows to show for [session]: the live catalog when attached, else the listed windows. */
private fun sessionWindows(
    collection: WorkspaceCommands,
    host: SavedHost,
    session: SessionSummary,
): List<WindowSummary> {
    val live = collection.windowCatalog(host, session)
    if (live.isEmpty()) return session.windowList
    val labels = windowLabels(live, host.address)
    val activeById = session.windowList.associate { it.id to it.active }
    return live.mapIndexed { index, window ->
        WindowSummary(
            id = window.id,
            index = index.toUInt(),
            displayName = labels.getValue(window.id),
            active = activeById[window.id] == true,
            name = window.name,
        )
    }
}

/** Window IDs in [session]'s server generation that already have a tile in [saved]. */
private fun openWindowIdsFor(
    saved: SavedCollection?,
    hostId: String,
    session: SessionSummary,
): Set<ULong> {
    val id = session.identity ?: return emptySet()
    return saved
        ?.tiles
        .orEmpty()
        .filter {
            it.hostId == hostId &&
                it.identity.serverPid == id.serverPid &&
                it.identity.serverStarted == id.serverStarted
        }
        .mapNotNull { it.windowId }
        .toSet()
}

/**
 * The collection's route, which the desktop draws. It reports itself on screen from composition
 * until disposal.
 */
@Composable
private fun ViewDesktopRoute(onShown: (Boolean) -> Unit) {
    val current by rememberUpdatedState(onShown)
    DisposableEffect(Unit) {
        current(true)
        onDispose { current(false) }
    }
}

@Composable
fun TntmuxNavigation(
    hostsViewModel: HostsViewModel,
    /**
     * Returns the factory of a host's session list ViewModel. The navigation entry that shows the
     * list keeps the ViewModel until the entry leaves the back stack.
     */
    sessionViewModelFactory: (SavedHost) -> ViewModelProvider.Factory,
    /** The imported keys the host editor chooses from and imports. */
    sshKeysViewModel: SshKeysViewModel,
    terminalService: TerminalService,
    notificationOpenRequest: Int = 0,
    notificationsGranted: Boolean = true,
    /**
     * The banner's tap while notifications are off: Android's prompt or the app's notification
     * settings.
     */
    onEnableNotifications: () -> Unit,
    collection: WorkspaceCommands,
    onOpenedCollection: () -> Unit = {},
    /** App-owned session and window picker. */
    tilePicker: TilePicker,
    /**
     * Reports whether the collection's route is on screen. The desktop draws that route
     * (docs/rendering.md, "The GL desktop"), so the route composes nothing.
     */
    onDesktopShown: (Boolean) -> Unit = {},
    /** Reopens the workspace drawer when Back returns from a drawer-origin flow. */
    onReopenDrawer: () -> Unit = {},
    /** The routes that the desktop asks for from its drawer and sheets. */
    desktopRequests: Flow<DesktopRequest>,
    /** Optional energy recorder supplying redacted telemetry for support diagnostics. */
    energy: EnergyRecorder? = null,
    serviceForeground: () -> Boolean = { false },
    /** Optional on-device crash coordinator for listing and viewing local crash reports. */
    crashes: AppCrashCoordinator? = null,
    /** App-scoped configuration export/import controller surviving rotation and Back. */
    configTransfer: AppConfigTransferController? = null,
) {
    val hostsState by hostsViewModel.state.collectAsState()
    val sshKeysState by sshKeysViewModel.state.collectAsState()
    // Tailscale check-mode links of held logins, offered wherever a host's sessions are loading.
    val signIns = terminalService.signIns
    val backStack = rememberNavBackStack(CollectionRoute)
    // Drawer-origin flows step back into the open drawer; explicit Done, opening a tile,
    // notification taps, and tile-origin flows return to the bare desktop.
    var reopenDrawerOnBack by rememberSaveable { mutableStateOf(false) }
    val currentReopenDrawer by rememberUpdatedState(onReopenDrawer)
    val returnToDesktop: () -> Unit = {
        reopenDrawerOnBack = false
        returnToCollection(backStack)
    }
    val goBack: () -> Unit = {
        if (backStack.size == 2 && reopenDrawerOnBack) {
            reopenDrawerOnBack = false
            currentReopenDrawer()
        }
        popChildRoute(backStack)
    }
    val workspaceState by collection.connections.collectAsState()
    val chooseTile: (SavedTile) -> Unit = { tile ->
        val available =
            (hostsState as? HostsUiState.Ready)?.hosts?.any { it.id == tile.hostId } == true
        pushDistinctRoute(
            backStack,
            if (available) SessionsRoute(tile.hostId, tile.id) else ChooseHostRoute(tile.id),
        )
    }
    val currentChooseTile by rememberUpdatedState(chooseTile)
    val desktopRequest: (DesktopRequest) -> Unit = { request ->
        val fromDesktop = backStack.size == 1 && backStack.lastOrNull() == CollectionRoute
        when (request) {
            DesktopRequest.Connections -> {
                if (fromDesktop) reopenDrawerOnBack = true
                pushDistinctRoute(backStack, ConnectionsRoute)
            }
            DesktopRequest.Settings -> {
                if (fromDesktop) reopenDrawerOnBack = true
                pushDistinctRoute(backStack, SettingsRoute)
            }
            is DesktopRequest.ChooseSession -> {
                if (fromDesktop) reopenDrawerOnBack = false
                currentChooseTile(request.tile)
            }
            is DesktopRequest.ChooseHost -> {
                if (fromDesktop) reopenDrawerOnBack = false
                pushDistinctRoute(backStack, ChooseHostRoute(request.tile.id))
            }
            is DesktopRequest.HostSettings -> {
                if (fromDesktop) reopenDrawerOnBack = false
                pushDistinctRoute(backStack, HostPinsRoute(request.hostId))
            }
            is DesktopRequest.CrashReport -> {
                if (fromDesktop) reopenDrawerOnBack = false
                pushDistinctRoute(backStack, BugReportRoute(crashId = request.crashId))
            }
        }
    }
    // The collector runs as long as the routes do.
    LaunchedEffect(desktopRequests, block = routeRequests(desktopRequests, desktopRequest))
    // Picker completions are handled by the current navigation, even after recreation.
    val opened by tilePicker.opened.collectAsState()
    LaunchedEffect(opened) {
        opened?.let { tile ->
            tilePicker.openedHandled(tile)
            pickerOpened(collection, backStack, tile, returnToDesktop, onOpenedCollection)
        }
    }
    // The notification opens the workspace; terminals open only as its tiles.
    LaunchedEffect(notificationOpenRequest) {
        if (notificationOpenRequest > 0) returnToDesktop()
    }
    Column(Modifier.fillMaxSize()) {
        if (!notificationsGranted && workspaceState.phase != WorkspacePhase.IDLE) {
            Text(
                stringResource(UiR.string.notifications_off),
                Modifier.fillMaxWidth().clickable(onClick = onEnableNotifications).padding(8.dp),
            )
        }
        workspaceState.error?.let { Text(it) }
        NavDisplay(
            backStack = backStack,
            modifier = Modifier.weight(1f),
            onBack = goBack,
            entryDecorators =
                listOf(
                    rememberSaveableStateHolderNavEntryDecorator(),
                    rememberEntryViewModelStoreDecorator(),
                ),
            entryProvider = { key ->
                when (val route = key as AppRoute) {
                    CollectionRoute -> NavEntry(key) { ViewDesktopRoute(onDesktopShown) }
                    is TileRoute ->
                        NavEntry(key) {
                            TileRouteDestination(
                                route.tileId,
                                collection,
                                onBack = goBack,
                                onReady = {
                                    if (backStack.lastOrNull() == route) returnToDesktop()
                                },
                            )
                        }
                    ConnectionsRoute,
                    is ChooseHostRoute,
                    is EditHostRoute ->
                        NavEntry(key) {
                            val saved = collection.state.collectAsState().value.saved
                            val openTileCounts =
                                remember(saved?.tiles) {
                                    saved?.tiles.orEmpty().groupingBy { it.hostId }.eachCount()
                                }
                            HostsScreen(
                                // Closing leaves this route alone (never one a stray second close
                                // finds on top), with no "Host updated" left behind for a later
                                // host list.
                                edit =
                                    (route as? EditHostRoute)?.let { editRoute ->
                                        HostEdit(editRoute.hostId) {
                                            hostsViewModel.dismissNotice()
                                            backStack.remove(editRoute)
                                        }
                                    },
                                state = hostsState,
                                onRetry = hostsViewModel::retryLoad,
                                onSubmitHost = hostsViewModel::submitHost,
                                onToggleFavorite = hostsViewModel::toggleFavorite,
                                onDeleteHost = hostsViewModel::deleteHost,
                                onDiscover = hostsViewModel::discover,
                                onSaveToken = hostsViewModel::saveToken,
                                onClearToken = hostsViewModel::clearToken,
                                onDismissNotice = hostsViewModel::dismissNotice,
                                onDeviceKeyInstallCommand = hostsViewModel::deviceKeyInstallCommand,
                                onShowNotice = hostsViewModel::showNotice,
                                importedKeyIds =
                                    remember(sshKeysState.keys) {
                                        sshKeysState.keys.mapTo(HashSet()) { it.id }
                                    },
                                title =
                                    if (route is ChooseHostRoute)
                                        stringResource(R.string.app_choose_host)
                                    else null,
                                openTileCounts = openTileCounts,
                                onBack = goBack,
                                onDone = returnToDesktop,
                                onOpenSessions = { host ->
                                    val next =
                                        SessionsRoute(host.id, (route as? ChooseHostRoute)?.tileId)
                                    pushDistinctRoute(backStack, next)
                                },
                                onHostSettings = { host ->
                                    val next = HostPinsRoute(host.id)
                                    pushDistinctRoute(backStack, next)
                                },
                                keyPicker =
                                    remember(sshKeysState, sshKeysViewModel) {
                                        appHostKeyPicker(sshKeysState, sshKeysViewModel)
                                    },
                            )
                        }
                    is SessionsRoute ->
                        NavEntry(key) {
                            SessionRouteDestination(
                                route = route,
                                hostsState = hostsState,
                                collection = collection,
                                tilePicker = tilePicker,
                                sessionViewModelProvider =
                                    sessionViewModels(
                                        LocalEntryViewModelStoreOwner.current,
                                        sessionViewModelFactory,
                                    ),
                                signIns = signIns,
                                onRetryHosts = hostsViewModel::retryLoad,
                                onBack = goBack,
                                onDone = returnToDesktop,
                                onHostSettings = {
                                    pushDistinctRoute(backStack, HostPinsRoute(route.hostId))
                                },
                                onEditHost = {
                                    pushDistinctRoute(backStack, EditHostRoute(route.hostId))
                                },
                                onChooseAnotherHost =
                                    route.replaceTileId?.let { tileId ->
                                        { pushDistinctRoute(backStack, ChooseHostRoute(tileId)) }
                                    },
                            )
                        }
                    SettingsRoute ->
                        NavEntry(key) {
                            SettingsRouteDestination(
                                settings = collection.settings,
                                configTransfer = configTransfer,
                                onBack = goBack,
                                onDone = returnToDesktop,
                                onSupport = { pushDistinctRoute(backStack, SupportRoute) },
                                onAbout = { pushDistinctRoute(backStack, AboutRoute) },
                                onSshKeys = { pushDistinctRoute(backStack, SshKeysRoute) },
                            )
                        }
                    SupportRoute ->
                        NavEntry(key) {
                            SupportRouteDestination(
                                onBack = goBack,
                                onDone = returnToDesktop,
                                onExportBugReport = {
                                    pushDistinctRoute(backStack, BugReportRoute())
                                },
                                onOpenCrashReport = { crashId ->
                                    pushDistinctRoute(backStack, BugReportRoute(crashId = crashId))
                                },
                                collection = collection,
                                energy = energy,
                                serviceForeground = serviceForeground,
                                crashes = crashes,
                            )
                        }
                    AboutRoute ->
                        NavEntry(key) {
                            AboutRouteDestination(
                                onBack = goBack,
                                onDone = returnToDesktop,
                                onOpenDocument = { kind ->
                                    pushDistinctRoute(backStack, AboutDocumentRoute(kind))
                                },
                            )
                        }
                    is AboutDocumentRoute ->
                        NavEntry(key) {
                            AboutDocumentRouteDestination(
                                document = route.document,
                                onBack = goBack,
                                onDone = returnToDesktop,
                            )
                        }
                    is BugReportRoute ->
                        NavEntry(key) {
                            BugReportRouteDestination(
                                crashId = route.crashId,
                                hostsState = hostsState,
                                collection = collection,
                                energy = energy,
                                serviceForeground = serviceForeground,
                                crashes = crashes,
                                onBack = goBack,
                                onDone = returnToDesktop,
                            )
                        }
                    SshKeysRoute ->
                        NavEntry(key) {
                            val inputs = sshKeysInputs(hostsState)
                            SshKeysScreen(
                                sshKeysState,
                                inputs.keyUses,
                                inputs.deviceKey,
                                hostsViewModel::deviceKeyInstallCommand,
                                sshKeysViewModel,
                                onBack = goBack,
                                onDone = returnToDesktop,
                            )
                        }
                    is HostPinsRoute ->
                        NavEntry(key) {
                            HostPinsRouteDestination(
                                route = route,
                                hostsState = hostsState,
                                terminalService = terminalService,
                                onBack = goBack,
                                onDone = returnToDesktop,
                            )
                        }
                }
            },
        )
    }
}

@Composable
private fun SettingsRouteDestination(
    settings: SettingsRepository,
    configTransfer: AppConfigTransferController?,
    onBack: () -> Unit,
    onDone: () -> Unit,
    onSupport: () -> Unit,
    onAbout: () -> Unit,
    onSshKeys: () -> Unit,
) {
    var editingExtraKeys by rememberSaveable { mutableStateOf(false) }
    var editingShortcuts by rememberSaveable { mutableStateOf(false) }
    val transferPair = configTransfer?.let { rememberAppConfigTransfer(it) }
    RouteScaffold(
        title = stringResource(UiR.string.settings),
        onBack = onBack,
        onDone = onDone,
    ) {
        WorkspaceSettingsScreen(
            settings = settings,
            onEditKeys = { editingExtraKeys = true },
            onEditShortcuts = { editingShortcuts = true },
            onSupport = onSupport,
            onAbout = onAbout,
            onSshKeys = onSshKeys,
            configTransfer = transferPair?.first ?: ConfigTransferUiState(),
            configTransferActions = transferPair?.second,
        )
    }
    if (editingExtraKeys || editingShortcuts) {
        val preferences = settings.state.collectAsState().value.preferences
        if (editingExtraKeys) {
            ExtraKeysEditor(settings, preferences) { editingExtraKeys = false }
        }
        if (editingShortcuts) {
            KeyShortcutsEditor(settings, preferences) { editingShortcuts = false }
        }
    }
}

@Composable
private fun SupportRouteDestination(
    onBack: () -> Unit,
    onDone: () -> Unit,
    onExportBugReport: () -> Unit,
    onOpenCrashReport: (String) -> Unit,
    collection: WorkspaceCommands,
    energy: EnergyRecorder?,
    serviceForeground: () -> Boolean,
    crashes: AppCrashCoordinator?,
) {
    val context = LocalContext.current
    val version = remember(context) { context.versionName() }
    val scope = rememberCoroutineScope()
    var copying by remember { mutableStateOf(false) }
    var autoSendPending by remember { mutableStateOf(false) }
    val settingsState by collection.settings.state.collectAsState()
    val recentSummaries = crashes?.recentCrashes?.collectAsState()?.value.orEmpty()
    val sentIds = crashes?.sentCrashIds?.collectAsState()?.value.orEmpty()
    val recentItems =
        remember(recentSummaries, sentIds) {
            recentSummaries.map { it.toRecentCrashItem(sent = it.id in sentIds) }
        }
    val canSend = crashes?.canSendCrashReports == true
    RouteScaffold(
        title = stringResource(SettingsR.string.settings_support),
        onBack = onBack,
        onDone = onDone,
    ) {
        SupportScreen(
            onCopyDiagnostics = {
                if (copying) return@SupportScreen
                copying = true
                val isServiceForeground = serviceForeground()
                scope.launch {
                    try {
                        val parts =
                            collectDiagnosticReportParts(
                                context = context,
                                version = version,
                                collection = collection,
                                energy = energy,
                                isServiceForeground = isServiceForeground,
                            )
                        SupportDiagnostics.copyReport(
                            context,
                            parts.format(setupDetails = null, crashReport = null),
                        )
                    } finally {
                        copying = false
                    }
                }
            },
            onExportBugReport = onExportBugReport,
            recentCrashes = recentItems,
            onOpenCrashReport = onOpenCrashReport,
            autoSendCrashReports = settingsState.preferences.autoSendCrashReports,
            autoSendEditable = settingsState.editable && !autoSendPending,
            onAutoSendCrashReportsChange =
                if (canSend) {
                    { enabled ->
                        autoSendPending = true
                        scope.launch {
                            try {
                                collection.settings
                                    .update { it.copy(autoSendCrashReports = enabled) }
                                    .await()
                            } finally {
                                autoSendPending = false
                            }
                        }
                    }
                } else {
                    null
                },
            error = settingsState.error,
        )
    }
}

@Composable
private fun AboutRouteDestination(
    onBack: () -> Unit,
    onDone: () -> Unit,
    onOpenDocument: (AboutDocumentKind) -> Unit,
) {
    val context = LocalContext.current
    val version = remember(context) { context.versionName() }
    RouteScaffold(
        title = stringResource(UiR.string.about),
        onBack = onBack,
        onDone = onDone,
    ) {
        AboutScreen(
            version = version,
            openLink = { openWebLink(context, it) },
            onOpenDocument = onOpenDocument,
        )
    }
}

@Composable
private fun BugReportRouteDestination(
    crashId: String?,
    hostsState: HostsUiState,
    collection: WorkspaceCommands,
    energy: EnergyRecorder?,
    serviceForeground: () -> Boolean,
    crashes: AppCrashCoordinator?,
    onBack: () -> Unit,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val collectionLoaded = collection.state.collectAsState().value.saved != null
    var parts by remember { mutableStateOf<DiagnosticReportParts?>(null) }
    var crashReport by remember(crashId) { mutableStateOf<String?>(null) }
    var crashLoaded by remember(crashId) { mutableStateOf(crashId == null) }
    var includeSetupDetails by remember { mutableStateOf(false) }
    var setupDetails by remember { mutableStateOf<DiagnosticSetupDetails?>(null) }
    var sharing by remember { mutableStateOf(false) }
    var shareJob by remember { mutableStateOf<Job?>(null) }
    var crashSendError by remember(crashId) { mutableStateOf<String?>(null) }
    val sentIds = crashes?.sentCrashIds?.collectAsState()?.value.orEmpty()
    val sendingIds = crashes?.sendingCrashIds?.collectAsState()?.value.orEmpty()
    val canSendThisCrash =
        crashId != null &&
            (!crashLoaded || crashReport != null) &&
            crashes?.canSendCrashReports == true
    val crashSendStatus =
        when {
            crashId != null && crashId in sentIds -> CrashSendStatus.SENT
            crashId != null && crashId in sendingIds -> CrashSendStatus.SENDING
            else -> CrashSendStatus.IDLE
        }

    LaunchedEffect(context, collection, energy, collectionLoaded) {
        val isServiceForeground = serviceForeground()
        parts =
            collectDiagnosticReportParts(
                context = context,
                version = null,
                collection = collection,
                energy = energy,
                isServiceForeground = isServiceForeground,
            )
    }
    LaunchedEffect(crashId, crashes) {
        if (crashId == null) {
            crashReport = null
            crashLoaded = true
        } else {
            crashes?.acknowledge(crashId)
            crashReport = crashes?.readReport(crashId)
            crashLoaded = true
        }
    }
    LaunchedEffect(includeSetupDetails, hostsState, collection, collectionLoaded) {
        setupDetails =
            if (includeSetupDetails) {
                collectSetupDetails(context, hostsState, collection)
            } else {
                null
            }
    }
    val activeSetupDetails = if (includeSetupDetails) setupDetails else null
    val reportText =
        remember(parts, crashLoaded, crashReport, includeSetupDetails, activeSetupDetails) {
            val base = parts ?: return@remember null
            if (!crashLoaded) return@remember null
            if (includeSetupDetails && activeSetupDetails == null) null
            else base.format(activeSetupDetails, crashReport)
        }

    RouteScaffold(
        title =
            stringResource(
                if (crashId != null) SettingsR.string.settings_crash_report_title
                else SettingsR.string.settings_bug_report_title,
            ),
        onBack = onBack,
        onDone = onDone,
    ) {
        BugReportScreen(
            reportText = reportText,
            includeSetupDetails = includeSetupDetails,
            onIncludeSetupDetailsChange = { enabled ->
                shareJob?.cancel()
                shareJob = null
                sharing = false
                includeSetupDetails = enabled
                if (!enabled) setupDetails = null
            },
            onCopy = {
                reportText?.let { SupportDiagnostics.copyReport(context, it) }
            },
            onShare = {
                val report = reportText ?: return@BugReportScreen
                if (sharing) return@BugReportScreen
                sharing = true
                shareJob = scope.launch {
                    try {
                        shareDiagnosticReport(context, report)
                    } finally {
                        sharing = false
                        shareJob = null
                    }
                }
            },
            sharing = sharing,
            crashSendStatus = crashSendStatus,
            crashSendError = crashSendError,
            onSendCrashReport =
                if (canSendThisCrash) {
                    {
                        crashSendError = null
                        scope.launch {
                            when (
                                val result = crashes.sendCrashReport(crashId, automatic = false)
                            ) {
                                is SentryUploadResult.Sent -> crashSendError = null
                                is SentryUploadResult.RateLimited ->
                                    crashSendError =
                                        result.retryAfterSeconds?.let { seconds ->
                                            resources.getString(
                                                SettingsR.string
                                                    .settings_crash_report_rate_limited_seconds,
                                                seconds,
                                            )
                                        }
                                            ?: resources.getString(
                                                SettingsR.string.settings_crash_report_rate_limited,
                                            )
                                is SentryUploadResult.Failed ->
                                    crashSendError =
                                        resources.getString(
                                            SettingsR.string.settings_crash_report_send_failed,
                                            result.message,
                                        )
                            }
                        }
                    }
                } else {
                    null
                },
        )
    }
}

@Composable
private fun AboutDocumentRouteDestination(
    document: AboutDocumentKind,
    onBack: () -> Unit,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    val paragraphs =
        remember(context, document) {
            aboutDocumentParagraphs(context.assets.readAboutDocument(document.asset))
        }
    RouteScaffold(
        title = document.title(),
        onBack = onBack,
        onDone = onDone,
    ) {
        AboutDocumentScreen(paragraphs)
    }
}

@Composable
internal fun TileRouteDestination(
    tileId: String,
    collection: WorkspaceCommands,
    onBack: () -> Unit,
    onReady: () -> Unit,
) {
    val collectionState by collection.state.collectAsState()
    val tile = collectionState.saved?.tiles?.firstOrNull { it.id == tileId }
    if (tile == null) {
        RouteFailure(
            stringResource(R.string.app_tile_closed),
            stringResource(R.string.app_tile_removed),
            null,
            onBack,
        )
    } else {
        // Never mount a second presenter during a NavDisplay transition.
        val currentReady by rememberUpdatedState(onReady)
        LaunchedEffect(tileId) { if (collection.focus(tileId).await()) currentReady() }
        Text(collectionState.error ?: stringResource(R.string.app_opening_workspace))
    }
}

@Composable
private fun SessionRouteDestination(
    route: SessionsRoute,
    hostsState: HostsUiState,
    collection: WorkspaceCommands,
    tilePicker: TilePicker,
    sessionViewModelProvider: (SavedHost) -> SessionListViewModel,
    signIns: StateFlow<Map<SignInHost, String>>,
    onRetryHosts: () -> Unit,
    onBack: () -> Unit,
    onDone: () -> Unit,
    onHostSettings: () -> Unit,
    onEditHost: () -> Unit,
    onChooseAnotherHost: (() -> Unit)?,
) {
    when (hostsState) {
        HostsUiState.Loading ->
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    modifier =
                        Modifier.described(stringResource(R.string.app_loading_selected_host)),
                )
            }
        is HostsUiState.Failed ->
            RouteFailure(
                title = stringResource(UiR.string.host_settings_failed),
                message = hostsState.message.localized(),
                onRetry = onRetryHosts,
                onBack = onBack,
            )
        is HostsUiState.Ready -> {
            val host = hostsState.hosts.firstOrNull { it.id == route.hostId }
            if (host == null) {
                RouteFailure(
                    title = stringResource(UiR.string.host_unavailable),
                    message = stringResource(UiR.string.host_removed),
                    onRetry = null,
                    onBack = onBack,
                    secondaryAction =
                        onChooseAnotherHost?.let {
                            stringResource(SessionsR.string.sessions_choose_another_host) to it
                        },
                )
            } else {
                val viewModel = remember(host.id) { sessionViewModelProvider(host) }
                LaunchedEffect(host) {
                    viewModel.updateHost(host)
                    viewModel.routeEntered()
                }
                val state by viewModel.state.collectAsState()
                val pickerState by tilePicker.state.collectAsState()
                val saved = collection.state.collectAsState().value.saved
                SessionListScreen(
                    host = host,
                    state = state,
                    signIn = signIns.collectAsState().value[host.signInHost],
                    onBack = onBack,
                    onDone = onDone,
                    onRefresh = viewModel::refresh,
                    onRetry = viewModel::retry,
                    onDismissRefreshError = viewModel::dismissRefreshError,
                    onOpenSession = { session ->
                        tilePicker.pick(host, session, null, route.replaceTileId)
                    },
                    onOpenWindow = { session, window ->
                        tilePicker.pick(host, session, window, route.replaceTileId)
                    },
                    onCreateSession = { name ->
                        tilePicker.newSession(
                            host,
                            name,
                            viewModel::refresh,
                            route.replaceTileId,
                        )
                    },
                    onCreateWindow = { session, name ->
                        tilePicker.newWindow(
                            host,
                            session,
                            name,
                            viewModel::refresh,
                            route.replaceTileId,
                        )
                    },
                    windowsForSession = { session -> sessionWindows(collection, host, session) },
                    openWindowIds = { session -> openWindowIdsFor(saved, host.id, session) },
                    actionPending = pickerState.pending,
                    actionError = pickerState.error,
                    onDismissActionError = tilePicker::dismissError,
                    onAcceptHostKey = viewModel::acceptHostKey,
                    onCancelHostKey = viewModel::cancelHostKey,
                    onHostSettings = onHostSettings,
                    onEditHost = onEditHost,
                    onChooseAnotherHost = onChooseAnotherHost,
                    trustUi = AppHostTrustUi,
                )
            }
        }
    }
}

@Composable
private fun HostPinsRouteDestination(
    route: HostPinsRoute,
    hostsState: HostsUiState,
    terminalService: TerminalService,
    onBack: () -> Unit,
    onDone: () -> Unit,
) {
    val host = (hostsState as? HostsUiState.Ready)?.hosts?.firstOrNull { it.id == route.hostId }
    if (host == null) {
        RouteFailure(
            title = stringResource(UiR.string.host_unavailable),
            message = stringResource(UiR.string.host_removed),
            onRetry = null,
            onBack = onBack,
        )
    } else {
        HostPinsScreen(host = host, service = terminalService, onBack = onBack, onDone = onDone)
    }
}

@Composable
private fun RouteFailure(
    title: String,
    message: String,
    onRetry: (() -> Unit)?,
    onBack: () -> Unit,
    secondaryAction: Pair<String, () -> Unit>? = null,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        Text(message, modifier = Modifier.padding(vertical = 12.dp))
        if (onRetry != null) Button(onClick = onRetry) { Text(stringResource(UiR.string.retry)) }
        if (secondaryAction != null) {
            TextButton(onClick = secondaryAction.second) { Text(secondaryAction.first) }
        }
        TextButton(onClick = onBack) { Text(stringResource(UiR.string.back_to_hosts)) }
    }
}
