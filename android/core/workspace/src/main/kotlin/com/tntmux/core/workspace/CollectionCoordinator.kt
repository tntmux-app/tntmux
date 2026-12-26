package com.tntmux.core.workspace

import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.TerminalWindow
import com.tntmux.core.connections.TmuxClientService
import com.tntmux.core.connections.TmuxClientSize
import com.tntmux.core.connections.toCore
import com.tntmux.core.data.CollectionRepository
import com.tntmux.core.data.HostRepository
import com.tntmux.core.data.PreferencesRepository
import com.tntmux.core.model.ConfigBackup
import com.tntmux.core.model.ConfigBackupCodec
import com.tntmux.core.model.ConfigImportMode
import com.tntmux.core.model.ConfigImportOutcome
import com.tntmux.core.model.ConfigImportPlan
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.MAX_SESSION_COLORS
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.TEXT_STEP
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.barColorChoice
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.model.matchesHost
import com.tntmux.core.model.planConfigImport
import com.tntmux.core.model.raised
import com.tntmux.core.model.rememberedName
import com.tntmux.core.model.withTileBounds
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

data class CollectionState(
    val saved: SavedCollection? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val attention: Map<String, String> = emptyMap(),
    val exiting: Boolean = false,
    /**
     * Fullscreen's pinch scales for its tiles' text: kept while fullscreen lasts, through swipes
     * away and back, each tile's its own, and ended by any save that enters or leaves it.
     */
    val fullscreenScales: Map<String, Float> = emptyMap(),
)

/** Binding admission redirected a picker selection to the existing physical-window owner. */
internal class WindowSelectionRedirected : CancellationException()

/**
 * Main-dispatcher owner of durable user intent. Runtime ownership stays in WorkspaceCoordinator.
 * Screens reach it as [WorkspaceCommands]; the app's Activity and service also make its lifecycle
 * calls, such as [foregroundEntry], [backgrounded], and [restoreFromService].
 */
class CollectionCoordinator(
    private val repository: CollectionRepository,
    private val preferences: PreferencesRepository,
    internal val hosts: HostRepository,
    private val workspace: WorkspaceCoordinator,
    private val scope: CoroutineScope,
    /** The workspace's [ExitBarrier]: [exit] starts the write that the workspace's idle awaits. */
    private val exitBarrier: ExitBarrier,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val clients: TmuxClientService,
    /** The sessions the benchmark's seed lists ([benchSeed]). */
    internal val sessions: SessionService,
    /** Invoked best-effort after a Replace commit with the surviving host IDs. */
    private val onReplaceHostsRetained: suspend (Set<String>) -> Unit = {},
) : WorkspaceCommands {
    private val mutex = Mutex()
    private val collectionState = MutableStateFlow(CollectionState())
    override val state: StateFlow<CollectionState> = collectionState
    private val settingsState = MutableStateFlow(SettingsState())
    // Each write of the collection's state also tells Settings whether it has loaded, whether Exit
    // runs, and the error to show.
    private val mutableState =
        object {
            var value: CollectionState
                get() = collectionState.value
                set(next) {
                    collectionState.value = next
                    settingsState.value =
                        settingsState.value.copy(
                            loaded = next.saved != null,
                            editable = next.saved != null && !next.exiting,
                            error = next.error,
                        )
                }
        }

    override val settings: SettingsRepository =
        object : SettingsRepository {
            override val state: StateFlow<SettingsState> = settingsState

            override fun update(
                transform: (SavedPreferences) -> SavedPreferences,
            ): Deferred<Boolean> = command { savePreferences(transform) }
        }
    private val mutableReveal = MutableStateFlow<String?>(null)
    override val reveal: StateFlow<String?> = mutableReveal
    private val mutableExits = MutableStateFlow(0L)
    /** Completed Exits so far. An Activity created before the latest one closes the app. */
    val exits: StateFlow<Long> = mutableExits
    private val mutableRuntimeVersion = MutableStateFlow(0L)
    override val runtimeVersion: StateFlow<Long> = mutableRuntimeVersion
    override val hostCatalog: Flow<HostCatalog> =
        hosts.catalog.catch { /* Unreadable: hosts stay unknown, never seen as removed. */ }
    override val connections: StateFlow<WorkspaceState>
        get() = workspace.state

    override val signIns: StateFlow<Map<SignInHost, String>>
        get() = workspace.terminalService.signIns

    override fun monotonicNow(): Long = workspace.monotonicNow()

    private data class Runtime(val key: WorkspaceKey, val controller: TerminalController)

    private val runtime = mutableMapOf<String, Runtime>()
    private var entered = false
    private var foreground = false
    private var connectRequested = false
    private var importing = false
    private var generation = 0L
    private var exitJob: Job? = null
    private var pendingConnect: Job? = null
    private var loadJob: Job? = null
    private var serviceRestore: Job? = null
    private var serviceAdmission: Any? = null

    /**
     * Activity foreground entry only. Observation, navigation, and recreation cannot reconnect. A
     * deliberate entry reconnects even after Exit; only service restoration keeps honouring a
     * durable Exit.
     */
    fun foregroundEntry(deliberate: Boolean = true) {
        foreground = true
        workspace.uiForegrounded()
        if (connectRequested) command { connectAll() }
        if (entered) return
        if (deliberate) entered = true
        val saved = state.value.saved
        if (saved == null) {
            if (!state.value.loading) load()
        } else if (deliberate) command { reconnectOnEntry() }
    }

    /** Turns auto-resume back on only when an earlier Exit turned it off; no write otherwise. */
    private suspend fun reconnectOnEntry() {
        if (!state.value.saved!!.autoResume)
            try {
                save { it.copy(autoResume = true) }
            } catch (error: Exception) {
                // Never a "load" failure: the next deliberate entry, or Resume, tries again.
                entered = false
                failure(error, "The workspace could not resume. Reopen the app or Resume.")
                return
            }
        connectAll()
    }

    fun backgrounded() {
        foreground = false
        workspace.uiBackgrounded()
    }

    override fun retryLoad() {
        if (state.value.saved == null && !state.value.loading) load()
    }

    /** A promoted Android service may restore without granting UI/listing admission. */
    fun restoreFromService(): Job {
        serviceRestore?.cancel()
        val admission = generation
        val permit = Any()
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                if (state.value.exiting) return@launch
                serviceAdmission = permit
                try {
                    if (state.value.saved == null) load().join()
                    else
                        mutex.withLock {
                            if (admission == generation && state.value.saved?.autoResume == true)
                                connectAll()
                        }
                    // Idle-pool cleanup may hand admission to this worker. Keep
                    // the service permit alive through that handoff, outside the
                    // mutex needed by durable Exit and the deferred connection.
                    pendingConnect?.join()
                } catch (error: Exception) {
                    failure(error, "Workspace could not be restored. Open the app to retry.")
                } finally {
                    if (serviceAdmission === permit) serviceAdmission = null
                }
            }
        serviceRestore = job
        job.start()
        return job
    }

    private fun canConnect() = (foreground && entered) || serviceAdmission != null

    fun cancelServiceRestoration(job: Job) {
        if (serviceRestore === job) serviceAdmission = null
        job.cancel()
    }

    private fun load(): Job {
        loadJob?.let { if (!it.isCompleted) return it }
        val admission = generation
        mutableState.value = state.value.copy(loading = true, error = null)
        return scope
            .launch(start = CoroutineStart.LAZY) {
                try {
                    mutex.withLock {
                        val saved = repository.load()
                        val settings = preferences.load()
                        settingsState.value = settingsState.value.copy(preferences = settings)
                        mutableState.value = state.value.copy(saved = saved, loading = false)
                        // Service restoration alone keeps honouring a durable Exit.
                        if (admission == generation && !state.value.exiting) {
                            if (entered) reconnectOnEntry()
                            else if (serviceAdmission != null && saved.autoResume) connectAll()
                        }
                    }
                } catch (error: Exception) {
                    failure(error, "Workspace could not be loaded. Retry.")
                }
            }
            .also {
                loadJob = it
                it.start()
            }
    }

    private fun failure(error: Exception, message: String) {
        if (error is CancellationException) throw error
        mutableState.value = state.value.copy(loading = false, error = message)
    }

    private suspend fun save(transform: (SavedCollection) -> SavedCollection): SavedCollection {
        val previous = checkNotNull(state.value.saved) { "Load the workspace first" }
        val before = previous.fullscreenPresentationSet()
        val saved = repository.update(transform)
        val scales =
            state.value.fullscreenScales
                .takeIf { previous.fullscreenTileId != null && saved.fullscreenTileId != null }
                ?.filterKeys { id -> saved.tiles.any { it.id == id } }
                .orEmpty()
        mutableState.value =
            state.value.copy(saved = saved, error = null, fullscreenScales = scales)
        // Every tile leaving the fullscreen tile and its pre-sized neighbours (Restore, a swipe,
        // focus, move, close, navigation) sends its saved grid again; a failed save keeps the fits.
        (before - saved.fullscreenPresentationSet()).forEach { controller(it)?.presentGrid(null) }
        return saved
    }

    private suspend fun savePreferences(transform: (SavedPreferences) -> SavedPreferences) {
        checkNotNull(state.value.saved) { "Load the workspace first" }
        // Every write keeps the frame rates in range, as reading them does (PreferencesCodec).
        val updated = preferences.update { saved ->
            transform(saved).let {
                it.copy(
                    tileFrameRates = it.tileFrameRates.coerced(),
                    windowSizing = it.windowSizing.coerced(),
                )
            }
        }
        settingsState.value = settingsState.value.copy(preferences = updated)
        mutableState.value = state.value.copy(error = null)
    }

    /**
     * [block] on the workspace's scope, outliving the screen that asked for it (such as a tmux
     * `kill-window` and the tiles it closes).
     */
    internal fun <T> outliving(block: suspend () -> T): Deferred<T> = scope.async { block() }

    private fun command(block: suspend () -> Unit): Deferred<Boolean> {
        val admission = generation
        return scope.async {
            try {
                mutex.withLock {
                    check(admission == generation && !state.value.exiting) {
                        "Finish Exit before changing the workspace"
                    }
                    if (importing) return@withLock false
                    block()
                    admission == generation
                }
            } catch (error: Exception) {
                failure(error, error.message ?: "Workspace could not be saved. Retry.")
                false
            }
        }
    }

    override fun resume(): Job = command {
        save { it.copy(autoResume = true) }
        connectExplicitly()
    }

    private suspend fun connectExplicitly() {
        entered = true
        connectAll()
    }

    private suspend fun connectAll() {
        val admission = generation
        if (state.value.exiting) return
        if (importing || !canConnect()) {
            connectRequested = entered
            return
        }
        connectRequested = false
        if (workspace.state.value.phase == WorkspacePhase.STOPPING) {
            if (pendingConnect?.isCompleted != false)
                pendingConnect = scope.launch {
                    try {
                        workspace.disconnectAll().join()
                        mutex.withLock {
                            if (admission == generation) connectAll()
                        }
                    } catch (error: Exception) {
                        failure(error, "Workspace could not be restored. Resume to retry.")
                    }
                }
            return
        }
        val catalog = hosts.snapshot().hosts.associateBy { it.id }
        currentCoroutineContext().ensureActive()
        if (admission != generation) return
        if (!canConnect()) {
            connectRequested = entered
            return
        }
        state.value.saved!!.tiles.forEach { tile ->
            val host = catalog[tile.hostId]
            when {
                host == null -> attention(tile.id, "Saved host is missing. Choose a host/session.")
                !tile.matchesHost(host) ->
                    attention(tile.id, "Host connection settings changed. Choose a session again.")
                else -> admit(tile, host, admission)
            }
        }
    }

    private fun attention(id: String, message: String) {
        mutableState.value = state.value.copy(attention = state.value.attention + (id to message))
    }

    private fun runtimeChanged() {
        mutableRuntimeVersion.value++
    }

    private fun admit(tile: SavedTile, host: SavedHost, admission: Long) {
        runtime[tile.id]?.let { existing ->
            if (workspace.controller(existing.key) === existing.controller) return
            runtime.remove(tile.id)
            runtimeChanged()
        }
        try {
            val key = WorkspaceKey(host.id, tile.sessionId, tile.windowId, tile.id)
            val controller =
                workspace.open(
                    host,
                    tile.sessionId,
                    tile.identity.toCore(),
                    tile.windowId,
                    tile.paneId,
                    tile.id,
                    grid = tile.grid,
                    // Its panes' plugins follow Settings › Keyboard › Recognize programs
                    // (docs/program-plugins.md, "Detection, overrides, and the title bar").
                    recognizesPrograms = { settingsState.value.preferences.recognizePrograms },
                    commitGrid = { grid ->
                        mutex.withLock {
                            check(admission == generation) { "Exit interrupted sizing" }
                            val current = state.value.saved!!.tiles.first { it.id == tile.id }
                            if (current.grid != grid) save { it.withGridIntent(tile.id, grid) }
                        }
                    },
                ) { binding ->
                    mutex.withLock {
                        check(admission == generation) { "Exit interrupted attachment" }
                        // Close/reselection cancels and retires the old controller before
                        // replacing this record; the mutex serializes both sides. A
                        // removed record must never be recreated by a callback.
                        val current = state.value.saved!!.tiles.first { it.id == tile.id }
                        val duplicate =
                            state.value.saved!!.tiles.firstOrNull { other ->
                                other.id != tile.id &&
                                    other.windowId == binding.windowId &&
                                    other.matchesHost(host) &&
                                    other.identity.serverPid == tile.identity.serverPid &&
                                    other.identity.serverStarted == tile.identity.serverStarted
                            }
                        if (duplicate != null) {
                            if (
                                runtime[tile.id]?.controller?.windowSwitch?.value?.pending == true
                            ) {
                                save { it.raised(duplicate.id) }
                                throw WindowSelectionRedirected()
                            }
                            save { it.withDuplicateDropped(tile.id, duplicate.id) }
                            if (runtime.remove(tile.id) != null) runtimeChanged()
                            workspace.close(key)
                            throw kotlinx.coroutines.CancellationException(
                                "Focused existing linked window owner",
                            )
                        }
                        // No disk traffic for repeated snapshots/output. Pane replacement is
                        // durable.
                        if (
                            current.windowId != binding.windowId || current.paneId != binding.paneId
                        )
                            save { it.withBinding(tile.id, binding) }
                    }
                }
            runtime[tile.id] = Runtime(key, controller)
            runtimeChanged()
            mutableState.value = state.value.copy(attention = state.value.attention - tile.id)
        } catch (error: Exception) {
            attention(tile.id, error.message ?: "Connection could not start. Resume to retry.")
        }
    }

    override fun controller(tileId: String): TerminalController? =
        runtime[tileId]?.let {
            it.controller.takeIf { controller -> workspace.controller(it.key) === controller }
        }

    override fun open(
        host: SavedHost,
        session: SessionSummary,
        windowId: ULong?,
        replaceTileId: String?,
        windowName: String?,
    ): Deferred<Boolean> = command {
        val identity =
            requireNotNull(session.identity) { "Refresh the session listing before opening" }
        val saved = state.value.saved ?: error("Load the workspace first")
        // tmux numbers sessions and windows from 0 again after a restart: an old server's tile is
        // no duplicate.
        val duplicate =
            saved.tiles.firstOrNull {
                it.hostId == host.id &&
                    it.identity.serverPid == identity.serverPid &&
                    it.identity.serverStarted == identity.serverStarted &&
                    (if (windowId == null)
                        it.sessionId == session.id &&
                            (replaceTileId == null || it.id == replaceTileId)
                    else it.windowId == windowId)
            }
        // A duplicate is of this server, whose session ids are never reused: only its host's
        // connection settings can differ.
        require(
            duplicate == null || duplicate.id == replaceTileId || duplicate.matchesHost(host),
        ) {
            "The saved target changed. Use Choose session to explicitly replace its binding."
        }
        if (duplicate != null && replaceTileId == null) {
            save { it.raised(duplicate.id).copy(autoResume = true) }
            connectExplicitly()
        } else {
            require(duplicate == null || duplicate.id == replaceTileId) {
                "That target already has a tile. Focus it in the collection."
            }
            val old = replaceTileId?.let { id ->
                saved.tiles.firstOrNull { it.id == id } ?: error(TILE_CLOSED)
            }
            // Explicit reselection retires the old owner before replacing its durable binding.
            old?.let { runtime.remove(it.id) }
                ?.let { previous ->
                    runtimeChanged()
                    workspace.close(previous.key)
                    previous.controller.awaitClosed()
                }
            check(!state.value.exiting) { "Exit interrupted selection" }
            val placed = saved.withTileBounds()
            val tile =
                SavedTile(
                    old?.id ?: newId(),
                    host.id,
                    host.connectionFingerprint(),
                    session.id,
                    identity,
                    windowId,
                    bounds =
                        old?.let { previous -> placed.tiles.first { it.id == previous.id }.bounds },
                    // A reselected tile keeps its grid and text size too: it looks as it did, its
                    // new window sized to it as
                    // any tile's is.
                    grid = old?.grid,
                    textSize = old?.textSize,
                    sessionName = rememberedName(session.name),
                    windowName = windowId?.let { rememberedName(windowName) },
                    label = old?.label,
                    barColor = old?.barColor,
                )
            save { placed.withOpened(tile) }
            connectExplicitly()
        }
    }

    override fun windowCatalog(host: SavedHost, session: SessionSummary): List<TerminalWindow> =
        catalogOwner(host, session)?.let { it.second.windows.value }.orEmpty()

    override fun catalogOwner(
        host: SavedHost,
        session: SessionSummary,
    ): Pair<String, TerminalController>? =
        state.value.saved?.tiles?.firstNotNullOfOrNull { tile ->
            if (
                tile.matchesHost(host) &&
                    tile.sessionId == session.id &&
                    tile.identity == session.identity
            )
                controller(tile.id)
                    ?.takeIf { it.state.value is TerminalUiState.Live }
                    ?.let { tile.id to it }
            else null
        }

    override fun requestReveal(tileId: String) {
        mutableReveal.value = tileId
    }

    override fun revealHandled(tileId: String) {
        mutableReveal.compareAndSet(tileId, null)
    }

    override fun addWindow(sourceId: String, windowId: ULong): Deferred<Boolean> = command {
        val source =
            checkNotNull(state.value.saved!!.tiles.firstOrNull { it.id == sourceId }) {
                "That tile was closed."
            }
        val window = controller(sourceId)?.windows?.value?.firstOrNull { it.id == windowId }
        checkNotNull(window) { "Refresh the window catalog first" }
        val existing =
            state.value.saved!!.tiles.firstOrNull {
                it.hostId == source.hostId &&
                    it.identity.serverPid == source.identity.serverPid &&
                    it.identity.serverStarted == source.identity.serverStarted &&
                    it.windowId == windowId
            }
        if (existing != null) save { it.raised(existing.id) }
        else {
            val tile = source.forWindow(newId(), windowId, window.name)
            save { it.withWindowTile(tile) }
            connectExplicitly()
        }
    }

    override fun setLabel(tileId: String, label: String): Deferred<Boolean> = command {
        tileLabelProblem(label)?.let { throw IllegalArgumentException(it) }
        save { it.withLabel(tileId, label) }
    }

    override fun setTileColor(tileId: String, color: String): Deferred<Boolean> = command {
        val hex = barColorChoice(color)
        save { it.withTileColor(tileId, hex) }
    }

    override fun setSessionColor(
        tileId: String,
        session: String,
        color: String,
    ): Deferred<Boolean> = command {
        val hex = barColorChoice(color)
        val name = requireNotNull(rememberedName(session)) { "This session's name can't be saved." }
        val hostId =
            requireNotNull(state.value.saved!!.tiles.firstOrNull { it.id == tileId }) {
                    "That tile was closed."
                }
                .hostId
        // Only a new one needs room: the host catalog is read only then.
        val known =
            if (
                hex != null &&
                    state.value.saved!!.sessionColorsExcept(hostId, name).size >= MAX_SESSION_COLORS
            )
                hosts.snapshot().hosts.map { it.id }.toSet()
            else null
        save { it.withSessionColor(tileId, hostId, name, hex, known) }
    }

    override fun setConnectionColor(hostId: String, color: String): Deferred<Boolean> = command {
        hosts.setBarColor(hostId, barColorChoice(color))
        // Saved, as a workspace save says so.
        mutableState.value = state.value.copy(error = null)
    }

    /**
     * After tmux renamed a session from [from] to [to]: its tiles ([tileIds], as they were when the
     * rename went) remember the new name, and its title bar color moves with it, replacing any a
     * session of that name had. With every one of those tiles gone meanwhile, nothing changes.
     */
    fun sessionRenamed(tileIds: Set<String>, from: String, to: String): Deferred<Boolean> =
        command {
            save { it.withSessionRenamed(tileIds, from, to) }
        }

    override suspend fun clientSizes(tileId: String): Pair<String, List<TmuxClientSize>> {
        val tile =
            state.value.saved?.tiles?.firstOrNull { it.id == tileId }
                ?: throw SessionListFailure(SessionFailureKind.CLOSED, "That tile was closed.")
        val host = checkedHost(tile)
        return host.displayName.ifBlank { host.address } to clients.clientSizes(host, tile.identity)
    }

    override suspend fun checkedHost(tile: SavedTile): SavedHost =
        hosts.snapshot().hosts.firstOrNull { it.id == tile.hostId }?.takeIf(tile::matchesHost)
            ?: throw SessionListFailure(
                SessionFailureKind.PROTOCOL,
                "Choose a session for this tile again first.",
            )

    override fun switchWindow(tileId: String, windowId: ULong): Deferred<Boolean> = command {
        val source =
            state.value.saved!!.tiles.firstOrNull { it.id == tileId }
                ?: error("That tile was closed.")
        val target = controller(tileId) ?: error("Connect this tile before choosing a window.")
        check(
            target.state.value is TerminalUiState.Live &&
                target.windows.value.any { it.id == windowId },
        ) {
            "Refresh the window catalog first."
        }
        val existing =
            state.value.saved!!.tiles.firstOrNull { other ->
                other.windowId == windowId &&
                    other.hostId == source.hostId &&
                    other.hostFingerprint == source.hostFingerprint &&
                    other.identity.serverPid == source.identity.serverPid &&
                    other.identity.serverStarted == source.identity.serverStarted
            }
        // In fullscreen, choosing a window that another tile shows moves fullscreen to that tile.
        if (existing != null) save { it.withWindowOwnerShown(existing.id) }
        else
            check(target.selectWindow(windowId)) {
                "Finish the current terminal edit before choosing a window."
            }
    }

    override fun focus(tileId: String): Deferred<Boolean> = command {
        save { it.raised(tileId) }
    }

    override fun clearFocus(): Deferred<Boolean> = command {
        save { it.copy(focusedTileId = null, fullscreenTileId = null) }
    }

    override fun navigate(request: NavigationRequest): Deferred<Boolean> {
        val admission = generation
        return command {
            save {
                check(admission == generation) { "Exit interrupted navigation" }
                it.applyNavigation(request)
            }
        }
    }

    override fun setBounds(
        tileId: String,
        bounds: TileRect,
        viewport: DesktopViewport?,
    ): Deferred<Boolean> = command { save { it.withBounds(tileId, bounds, viewport) } }

    override fun resizeTile(
        tileId: String,
        expectedBounds: TileRect,
        bounds: TileRect,
        resize: TileGridResize?,
        expectedGrid: TerminalGrid?,
    ): Deferred<Boolean> {
        val admission = generation
        return command {
            val target = controller(tileId)
            if (resize != null)
                check(resizable(target, expectedGrid)) {
                    "Terminal changed during resizing. Try again."
                }
            save { it.withResize(tileId, expectedBounds, bounds, resize) }
            // A transient loss during disk I/O must retain this already-durable intent for
            // reconnect.
            if (resize != null) applyIfCurrent(admission, tileId, target!!, resize.grid)
        }
    }

    override fun scaleTileGrid(
        tileId: String,
        expectedBounds: TileRect,
        expectedGrid: TerminalGrid,
        grid: TerminalGrid,
    ): Deferred<Boolean> {
        val admission = generation
        return command {
            val target = controller(tileId)
            check(resizable(target, expectedGrid)) {
                "Terminal changed during resizing. Try again."
            }
            save { it.withScaledGrid(tileId, expectedBounds, grid) }
            applyIfCurrent(admission, tileId, target!!, grid)
        }
    }

    /** A grid edit needs a Live, settled terminal still showing the grid the edit started from. */
    private fun resizable(target: TerminalController?, expectedGrid: TerminalGrid?): Boolean =
        target != null &&
            target.state.value is TerminalUiState.Live &&
            target.frame.value!!.grid == expectedGrid &&
            !target.gridUpdate.value.pending &&
            target.paneEditMode.value == PaneEditMode.NONE &&
            !target.paneEditUpdate.value.pending &&
            !target.windowSwitch.value.pending

    /** Sends a durable grid only to the same live owner the edit was admitted for. */
    private fun applyIfCurrent(
        admission: Long,
        tileId: String,
        target: TerminalController,
        grid: TerminalGrid,
    ) {
        if (admission == generation && controller(tileId) === target)
            target.applySavedGridIntent(grid)
    }

    override fun setViewport(
        viewport: DesktopViewport,
        restoreDesktop: Boolean,
    ): Deferred<Boolean> = command {
        save { it.withViewport(viewport, restoreDesktop) }
    }

    /**
     * The benchmark suite's layout ([BenchCommands]): saved at once, then each named tile's grid
     * sent to its owner.
     */
    internal fun applyBenchLayout(layout: BenchLayout): Deferred<Boolean> {
        val admission = generation
        return command {
            val saved = save { it.withBenchLayout(layout) }
            // Bench runs compare the same desktop without the extra-keys row.
            savePreferences { it.withBenchLayout(layout) }
            for (tile in saved.tiles) {
                if (tile.windowId?.let(layout.tiles::containsKey) != true) continue
                controller(tile.id)?.let { applyIfCurrent(admission, tile.id, it, tile.grid!!) }
            }
        }
    }

    override fun fullscreen(tileId: String?): Deferred<Boolean> = command {
        save { it.withFullscreen(tileId) }
    }

    override fun scaleFullscreen(tileId: String, scale: Float) {
        val current = state.value
        if (current.saved?.fullscreenTileId == null) return
        val scales = current.fullscreenScales
        mutableState.value =
            current.copy(
                fullscreenScales =
                    scales + (tileId to ((scales[tileId] ?: 1f) * scale).coerceIn(.25f, 4f)),
            )
    }

    override fun stepText(tileId: String, bigger: Boolean) {
        if (state.value.saved?.fullscreenTileId == tileId)
            scaleFullscreen(tileId, if (bigger) TEXT_STEP else 1f / TEXT_STEP)
        else controller(tileId)?.stepText(bigger)
    }

    /**
     * The activity's saved [scales], for a workspace not yet loaded: after process death, which
     * restores fullscreen with it. A loaded workspace's own are current, even none.
     */
    fun restoreFullscreenScales(scales: Map<String, Float>) {
        if (state.value.saved == null)
            mutableState.value = state.value.copy(fullscreenScales = scales)
    }

    override fun closeTile(tileId: String): Deferred<Boolean> = closeTiles(setOf(tileId))

    /**
     * Closes [tileIds] together (a killed session's tiles): one save, then each one's connection.
     */
    fun closeTiles(tileIds: Set<String>): Deferred<Boolean> = command {
        save { it.withoutTiles(tileIds) }
        var removed = false
        tileIds.forEach { id ->
            runtime.remove(id)?.let {
                removed = true
                workspace.close(it.key)
            }
        }
        if (removed) runtimeChanged()
        mutableState.value = state.value.copy(attention = state.value.attention - tileIds)
    }

    override fun exit(): Job {
        exitJob?.let { if (!it.isCompleted) return it }
        ++generation
        serviceAdmission = null
        serviceRestore?.cancel()
        connectRequested = false
        mutableReveal.value = null
        mutableState.value = state.value.copy(exiting = true, error = null)
        // A timed-out presentation never cancels/replaces the actual disk work.
        val committed =
            exitBarrier.write?.takeUnless { it.isCancelled }
                ?: CompletableDeferred<Unit>().also { signal ->
                    exitBarrier.write = signal
                    scope.launch {
                        try {
                            mutex.withLock {
                                val saved = repository.update { it.copy(autoResume = false) }
                                if (state.value.saved == null) {
                                    val settings =
                                        try {
                                            preferences.load()
                                        } catch (_: IOException) {
                                            // Exit is durable. The next entry can retry the read.
                                            return@withLock
                                        }
                                    settingsState.value =
                                        settingsState.value.copy(preferences = settings)
                                }
                                mutableState.value =
                                    state.value.copy(saved = saved, loading = false)
                            }
                            signal.complete(Unit)
                        } catch (error: Exception) {
                            signal.completeExceptionally(error)
                        }
                    }
                }
        if (runtime.isNotEmpty()) {
            runtime.clear()
            runtimeChanged()
        }
        val cleanup = workspace.disconnectAll()
        return scope
            .launch {
                try {
                    withTimeout(6_000) {
                        committed.await()
                        cleanup.join()
                        check(workspace.state.value.phase == WorkspacePhase.IDLE) {
                            "Connections are still closing. Retry Exit."
                        }
                    }
                    exitBarrier.write = null
                    mutableState.value = state.value.copy(exiting = false, error = null)
                    // The next deliberate Activity entry reconnects; this one closes the app.
                    entered = false
                    workspace.energy.exited()
                    mutableExits.value++
                } catch (error: Exception) {
                    if (
                        error is CancellationException &&
                            error !is kotlinx.coroutines.TimeoutCancellationException
                    )
                        throw error
                    mutableState.value =
                        state.value.copy(error = "Exit could not be completed. Retry Exit.")
                    // Keep admission closed on failure, including already-queued commands.
                }
            }
            .also { exitJob = it }
    }

    override fun runTmux(manage: TmuxManage, name: String): Deferred<String?> = outliving {
        val controller = controller(manage.tileId)
        // Whether the pane is its window's last as tmux kills it, not as the menu opened: a pane
        // may have come or gone.
        val lastPane =
            controller?.frame?.value?.let { it.id == manage.windowId && it.panes.size == 1 } == true
        // The session's tiles as the edit goes: one closing meanwhile leaves the others to follow a
        // rename.
        val sessionTiles = state.value.saved!!.sessionTileIds(manage.tileId)
        val problem =
            if (controller == null) "Connect this tile first." else controller.manage(manage, name)
        if (problem == null)
            when (manage.kind) {
                TmuxManageKind.KILL_WINDOW -> closeTile(manage.tileId)
                TmuxManageKind.KILL_PANE -> if (lastPane) closeTile(manage.tileId)
                TmuxManageKind.KILL_SESSION ->
                    state.value.saved?.let { closeTiles(it.sessionTileIds(manage.tileId)) }
                // Its tiles' remembered name and its title bar color follow it
                // (CollectionCoordinator.sessionRenamed).
                TmuxManageKind.RENAME_SESSION ->
                    sessionRenamed(sessionTiles, manage.target, name).await()
                else -> Unit
            }
        problem
    }

    private suspend fun <T> onCoordinatorScope(block: suspend () -> T): T = outliving {
        try {
            Result.success(block())
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Result.failure(error)
        }
    }
        .await()
        .getOrThrow()

    override suspend fun exportConfig(): ByteArray = onCoordinatorScope {
        val admission = generation
        val (catalog, saved, prefs) =
            mutex.withLock {
                if (importing) throw ConfigTransferUnavailableException()
                requireWorkspaceReady(admission)
                Triple(
                    hosts.snapshot(),
                    state.value.saved!!,
                    settingsState.value.preferences.copy(autoSendCrashReports = false),
                )
            }
        withContext(Dispatchers.Default) { ConfigBackupCodec.encode(catalog, saved, prefs) }
    }

    override suspend fun importConfig(
        backup: ConfigBackup,
        mode: ConfigImportMode,
    ): ConfigImportOutcome = onCoordinatorScope {
        val admission = generation
        val drain = mutex.withLock {
            if (importing) throw ConfigTransferUnavailableException()
            requireWorkspaceReady(admission)
            if (mode == ConfigImportMode.REPLACE) {
                // Pre-validate all three planned documents before retiring live tiles.
                planConfigImport(
                    currentHosts = hosts.snapshot(),
                    currentWorkspace = state.value.saved!!,
                    currentPreferences = settingsState.value.preferences,
                    backup = backup,
                    mode = mode,
                    newId = newId,
                )
                importing = true
                if (runtime.isNotEmpty()) {
                    runtime.clear()
                    runtimeChanged()
                }
                workspace.disconnectAll()
            } else {
                importing = true
                null
            }
        }
        try {
            // Await connection drain outside the mutex so a concurrent Exit cannot deadlock on
            // ExitBarrier.
            drain?.join()
            mutex.withLock {
                requireWorkspaceReady(admission)
                if (mode == ConfigImportMode.REPLACE) {
                    check(workspace.state.value.phase == WorkspacePhase.IDLE) {
                        workspace.state.value.error
                            ?: "Connections could not be closed safely. Retry."
                    }
                }
                val outcome =
                    try {
                        val previousHosts = hosts.snapshot()
                        val previousWorkspace = state.value.saved!!
                        val previousPreferences = settingsState.value.preferences
                        val plan =
                            planConfigImport(
                                currentHosts = previousHosts,
                                currentWorkspace = previousWorkspace,
                                currentPreferences = previousPreferences,
                                backup = backup,
                                mode = mode,
                                newId = newId,
                            )
                        val (savedPreferences, savedCollection) =
                            commitConfigImport(previousHosts, previousPreferences, plan)
                        if (mode == ConfigImportMode.REPLACE) {
                            val retainedIds = plan.hosts.mapTo(HashSet()) { it.id }
                            withContext(NonCancellable) {
                                try {
                                    onReplaceHostsRetained(retainedIds)
                                } catch (error: Exception) {
                                    if (error is CancellationException) throw error
                                }
                            }
                        }
                        settingsState.value =
                            settingsState.value.copy(preferences = savedPreferences)
                        if (mode == ConfigImportMode.REPLACE) mutableReveal.value = null
                        mutableState.value =
                            state.value.copy(
                                saved = savedCollection,
                                error = null,
                                attention =
                                    if (mode == ConfigImportMode.REPLACE) emptyMap()
                                    else state.value.attention,
                                fullscreenScales = emptyMap(),
                            )
                        if (mode == ConfigImportMode.MERGE) {
                            (previousWorkspace.fullscreenPresentationSet() -
                                    savedCollection.fullscreenPresentationSet())
                                .forEach { controller(it)?.presentGrid(null) }
                        }
                        plan.outcome
                    } catch (error: Exception) {
                        if (mode == ConfigImportMode.REPLACE) {
                            importing = false
                            try {
                                connectAll()
                            } catch (reconnectError: Exception) {
                                if (reconnectError is CancellationException) throw reconnectError
                            }
                        }
                        throw error
                    }
                importing = false
                connectAll()
                outcome
            }
        } finally {
            importing = false
        }
    }

    private fun requireWorkspaceReady(admission: Long) {
        if (admission != generation || state.value.exiting || state.value.saved == null) {
            throw ConfigTransferUnavailableException()
        }
    }

    private suspend fun commitConfigImport(
        previousHosts: HostCatalog,
        previousPreferences: SavedPreferences,
        plan: ConfigImportPlan,
    ): Pair<SavedPreferences, SavedCollection> =
        withContext(NonCancellable) {
            hosts.replaceAll(plan.hosts)
            val savedPreferences =
                try {
                    preferences.update { plan.preferences }
                } catch (error: Exception) {
                    runCatching { hosts.replaceAll(previousHosts.hosts) }
                    throw error
                }
            val savedCollection =
                try {
                    repository.update { plan.workspace }
                } catch (error: Exception) {
                    runCatching { preferences.update { previousPreferences } }
                    runCatching { hosts.replaceAll(previousHosts.hosts) }
                    throw error
                }
            savedPreferences to savedCollection
        }
}
