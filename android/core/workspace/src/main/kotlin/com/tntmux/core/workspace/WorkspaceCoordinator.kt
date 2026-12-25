package com.tntmux.core.workspace

import com.tntmux.core.connections.CreatedWindow
import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.TmuxClientService
import com.tntmux.core.connections.TmuxTargetService
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.connectionOnly
import com.tntmux.ffi.SessionIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

data class WorkspaceKey(
    val hostId: String,
    private val sessionId: ULong,
    private val windowId: ULong? = null,
    private val tileId: String? = null,
)

enum class WorkspacePhase {
    IDLE,
    STARTING,
    RUNNING,
    STOPPING,
    FAILED,
}

data class WorkspaceState(
    val epoch: Long = 0,
    val phase: WorkspacePhase = WorkspacePhase.IDLE,
    val sessions: List<WorkspaceKey> = emptyList(),
    val focused: WorkspaceKey? = null,
    val error: String? = null,
)

private const val CREATION_STOPPED =
    "Creation stopped before tmux confirmed it. Refresh before trying again."
/**
 * How long a recovered tile stays Live before its next failure counts as new rather than a relapse.
 */
private const val LIVE_SETTLED_MILLIS = 10_000L

/** Main-dispatcher confined. The service, not its presenters, owns these leases. */
class WorkspaceCoordinator(
    private val rawService: TerminalService,
    private val scope: CoroutineScope,
    private val startService: (Long) -> Unit,
    private val network: WorkspaceNetwork,
    private val recoveryPolicy: RecoveryPolicy = RecoveryPolicy(),
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    hostCatalog: Flow<HostCatalog>,
    /** Energy counters (docs/energy.md, "What the app records"); recording only. */
    internal val energy: WorkspaceEnergy,
    /** The collection's Exit write, which [disconnectAll] waits for before it reports idle. */
    private val exitBarrier: ExitBarrier,
    private val createController:
        (
            SavedHost,
            ULong,
            TileTarget,
            TileOwner,
            TileEnergy,
            TerminalService,
            CoroutineScope,
        ) -> TerminalController,
) {
    private val controllers = linkedMapOf<WorkspaceKey, TerminalController>()
    private val retiring = mutableListOf<TerminalController>()
    private val mutableState = MutableStateFlow(WorkspaceState())
    val state: StateFlow<WorkspaceState> = mutableState
    private var cleanup: Job? = null
    private var drain: Deferred<Result<Unit>>? = null
    private val listingRequests = mutableSetOf<Job>()
    private var uiForeground = false
    private var foregroundOwner: ForegroundOwner? = null

    private class RecoveryEntry(
        val host: SavedHost,
        val controller: TerminalController,
        val identity: SessionIdentity,
    ) {
        var pending = false
        var failures = 0
        var due = 0L
        var inFlight = false
        var lastExpedite: Long? = null
        /** It failed since it was last Live, so its next Live ends a recovery. */
        var recovering = false
        /**
         * When a recovery last went Live: a failure within [LIVE_SETTLED_MILLIS] is a relapse and
         * keeps backing off.
         */
        var liveAt: Long? = null
    }

    private class HostRecovery(val signal: Channel<Unit>, val job: Job)

    private val recovering = linkedMapOf<WorkspaceKey, RecoveryEntry>()
    private val hostRecovery = mutableMapOf<SavedHost, HostRecovery>()
    private val recoveryJobs = mutableSetOf<Job>() // includes cancelled, actually draining work
    private var networkObserver: AutoCloseable? = null
    private var networkEpoch = 0L
    private var networkHint = NetworkHint.UNKNOWN

    /**
     * The clock its retries are due by ([AutoRetry.nextAttemptAtMillis]), for showing how long
     * until the next.
     */
    fun monotonicNow(): Long = monotonicMillis()

    /** Only an already-promoted service can acknowledge a new epoch without a background start. */
    inner class ForegroundOwner(private val acknowledgeEpoch: (Long) -> Unit) : AutoCloseable {
        val isCurrent: Boolean
            get() = foregroundOwner === this

        fun acknowledge(epoch: Long) = acknowledgeEpoch(epoch)

        override fun close() {
            if (isCurrent) foregroundOwner = null
        }
    }

    /** Whether a promoted foreground service currently owns the workspace epoch. */
    val hasForegroundOwner: Boolean
        get() = foregroundOwner != null

    fun bindForegroundOwner(acknowledge: (Long) -> Unit): ForegroundOwner =
        ForegroundOwner(acknowledge).also { foregroundOwner = it }

    init {
        scope.launch {
            // A failed read does not invent an edit or invalidate the last
            // accepted catalog. Persisted updates reconcile even with no UI.
            hostCatalog
                .retryWhen { _, _ ->
                    delay(1_000)
                    true
                }
                .collect { catalog ->
                    val hosts = catalog.hosts.associateBy { it.id }
                    controllers.toList().forEach { (key, controller) ->
                        val updated = hosts[key.hostId]
                        if (updated == null) close(key) else controller.updateHost(updated)
                    }
                }
        }
    }

    private fun observeNetwork() {
        if (networkObserver != null) return
        val epoch = ++networkEpoch
        networkObserver = network.observe { hint ->
            scope.launch {
                if (epoch != networkEpoch) return@launch
                networkHint = hint
                if (hint == NetworkHint.AVAILABLE) recovering.keys.toList().forEach { expedite(it) }
                hostRecovery.values.toList().forEach { it.signal.trySend(Unit) }
            }
        }
    }

    private fun stopRecovery() {
        ++networkEpoch // invalidate queued callbacks before unregister/cancellation
        networkObserver?.let { runCatching { it.close() } }
        networkObserver = null
        networkHint = NetworkHint.UNKNOWN
        recovering.clear()
        hostRecovery.values.toList().forEach { it.job.cancel() }
    }

    private fun expedite(key: WorkspaceKey, manual: Boolean = false) {
        val entry = recovering[key] ?: return
        if (!manual && !entry.pending) return // hints never reopen healthy/attention entries
        if (entry.inFlight) return // its attempt shows already
        val now = monotonicMillis()
        val last = entry.lastExpedite
        if (last != null && now - last < 1_000) {
            // At most one expedited attempt a second: a hint within it is dropped, a Retry waits
            // for the second's end. An
            // attempt it adds there, or brings forward to there, is that second's.
            if (!manual) return
            val next = last + 1_000
            if (!entry.pending || next < entry.due) {
                entry.due = next
                entry.lastExpedite = next
            }
        } else {
            entry.lastExpedite = now
            entry.due = now
        }
        entry.pending = true
        // A Retry shows on a visible tile at once, though the host's worker may be busy with
        // another tile's check: a held
        // Tailscale sign-in can keep that waiting for up to 30 minutes.
        if (manual && entry.controller.wantsOutput) {
            entry.controller.recoveryWaiting(
                AutoRetry(entry.due.takeIf { it > now }, networkHint == NetworkHint.OFFLINE),
            )
        }
        launchRecovery(entry.host)
    }

    private fun recoveryResult(key: WorkspaceKey, entry: RecoveryEntry, retryable: Boolean?) {
        if (recovering[key] !== entry) return
        energy.recoveryResult(entry.host, retryable)
        when (retryable) {
            null -> {
                entry.pending = false
                entry.lastExpedite = null
                // Only the Live that ends a recovery starts the settle time; later reseeds keep it.
                if (entry.recovering) entry.liveAt = monotonicMillis()
                entry.recovering = false
            }
            // Waiting for the user ends the backoff: their Retry starts it again from the first
            // delay.
            false -> {
                entry.pending = false
                entry.failures = 0
                entry.liveAt = null
                entry.recovering = true
            }
            true -> {
                val wasPending = entry.pending
                // A first failure retries at once, unless the tile went Live from a recovery under
                // 10 s ago: then it keeps
                // backing off, so a tile that fails as soon as it reattaches can't reconnect at
                // full speed.
                val relapse =
                    entry.liveAt?.let { monotonicMillis() - it < LIVE_SETTLED_MILLIS } == true
                entry.pending = true
                entry.liveAt = null
                entry.recovering = true
                entry.failures =
                    if (wasPending || relapse) (entry.failures + 1).coerceAtMost(6) else 0
                entry.due = monotonicMillis() + recoveryPolicy.delayMillis(entry.failures)
                launchRecovery(entry.host)
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun launchRecovery(host: SavedHost) {
        if (state.value.phase != WorkspacePhase.RUNNING) return
        hostRecovery[host]?.let {
            it.signal.trySend(Unit)
            return
        }
        val signal = Channel<Unit>(Channel.CONFLATED)
        lateinit var worker: Job
        worker =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    while (true) {
                        // Coalesce entries opened/closed in this dispatcher turn.
                        yield()
                        val pending = recovering.filterValues { it.host == host && it.pending }
                        if (pending.isEmpty()) break
                        val active = pending.filterValues { it.controller.wantsOutput }
                        if (active.isEmpty()) {
                            signal.receive() // No background retry timer or radio wakeup.
                            continue
                        }
                        if (networkHint == NetworkHint.OFFLINE) {
                            pending.values.forEach {
                                it.controller.recoveryWaiting(AutoRetry(offline = true))
                            }
                            signal.receive()
                            continue
                        }
                        val earliest =
                            active.values.fold(Long.MAX_VALUE) { time, entry ->
                                minOf(time, entry.due)
                            }
                        val wait = (earliest - monotonicMillis()).coerceAtLeast(0)
                        if (wait > 0) {
                            // Each visible tile counts down to its own next attempt; dormant tiles
                            // wait quietly until shown.
                            val now = monotonicMillis()
                            active.values.forEach {
                                it.controller.recoveryWaiting(
                                    AutoRetry(nextAttemptAtMillis = maxOf(it.due, now)),
                                )
                            }
                            select<Unit> {
                                signal.onReceive {}
                                onTimeout(wait) {}
                            }
                            continue
                        }
                        val due = active.filterValues { it.due <= monotonicMillis() }
                        val launchable = mutableListOf<Pair<RecoveryEntry, Long>>()
                        try {
                            due.values.forEach {
                                it.inFlight = true
                                it.controller.recoveryAttempting()
                            }
                            val attemptStartedAt = monotonicMillis()
                            energy.recoveryAttempt(host)
                            val failure =
                                try {
                                    // Own credentials and native completion across cancellation.
                                    withContext(NonCancellable) { rawService.checkHost(host) }
                                    null
                                } catch (cancelled: CancellationException) {
                                    currentCoroutineContext().ensureActive()
                                    IllegalStateException(
                                        "Connection check was cancelled",
                                        cancelled,
                                    )
                                } catch (error: Exception) {
                                    error
                                }
                            // Independent leases, shared successful core pool. A failed
                            // host check is delivered once to each waiting controller,
                            // never followed by N doomed handshakes.
                            val afterCheckNow = monotonicMillis()
                            for ((key, entry) in due) {
                                if (
                                    recovering[key] === entry &&
                                        entry.pending &&
                                        entry.controller.wantsOutput
                                ) {
                                    launchable += entry to attemptStartedAt
                                } else {
                                    entry.inFlight = false
                                    if (recovering[key] === entry && entry.pending) {
                                        entry.controller.recoveryWaiting(
                                            AutoRetry(offline = networkHint == NetworkHint.OFFLINE),
                                        )
                                    }
                                }
                            }
                            if (failure == null) {
                                // Pick up same-host siblings that became due while checkHost ran so
                                // they join this wave instead of forcing a second host check.
                                // Snapshot entries first so synchronous Main.immediate state
                                // collectors cannot cause ConcurrentModificationException.
                                for ((key, entry) in recovering.entries.toList()) {
                                    if (
                                        recovering[key] === entry &&
                                            entry.host == host &&
                                            entry.pending &&
                                            !entry.inFlight &&
                                            entry.controller.wantsOutput &&
                                            entry.due <= afterCheckNow
                                    ) {
                                        entry.inFlight = true
                                        entry.controller.recoveryAttempting()
                                        if (
                                            recovering[key] === entry &&
                                                entry.pending &&
                                                entry.controller.wantsOutput
                                        ) {
                                            launchable += entry to afterCheckNow
                                        } else {
                                            entry.inFlight = false
                                        }
                                    }
                                }
                            }
                            launchable
                                .map { (entry, startedAt) ->
                                    scope.launch {
                                        try {
                                            entry.controller.recoverAttempt(failure, startedAt)
                                        } finally {
                                            entry.inFlight = false
                                        }
                                    }
                                }
                                .joinAll()
                        } finally {
                            due.values.forEach { it.inFlight = false }
                            launchable.forEach { (entry, _) -> entry.inFlight = false }
                        }
                    }
                } finally {
                    hostRecovery.remove(host) // map owns this job until its actual completion
                    signal.close()
                    recoveryJobs.remove(worker)
                }
            }
        hostRecovery[host] = HostRecovery(signal, worker)
        recoveryJobs += worker
        worker.start()
    }

    /** Admit before credentials/IO dispatch; retain ownership until actual completion. */
    fun ownSessionService(delegate: SessionService): SessionService = SessionService { host ->
        owned("Session loading stopped. Refresh to try again.") { delegate.listSessions(host) }
    }

    /**
     * Explicit creation shares listing admission, and Exit cancels and drains it as it does
     * listing.
     */
    fun ownTargetService(delegate: TmuxTargetService): TmuxTargetService =
        object : TmuxTargetService {
            override suspend fun newSession(host: SavedHost, name: String): CreatedWindow =
                owned(CREATION_STOPPED) { delegate.newSession(host, name) }

            override suspend fun newWindow(
                host: SavedHost,
                session: SessionSummary,
                name: String,
            ): CreatedWindow = owned(CREATION_STOPPED) { delegate.newWindow(host, session, name) }
        }

    /**
     * Client sizes share listing admission: they run in the foreground only, and Exit cancels and
     * drains them.
     */
    fun ownClientService(delegate: TmuxClientService): TmuxClientService =
        TmuxClientService { host, identity ->
            owned("Finding tmux clients stopped. Try again.") {
                delegate.clientSizes(host, identity)
            }
        }

    private suspend fun <T> owned(stopped: String, block: suspend () -> T): T {
        fun interrupted() = SessionListFailure(SessionFailureKind.CONNECTION, stopped)
        if (
            !uiForeground ||
                state.value.phase == WorkspacePhase.STOPPING ||
                state.value.phase == WorkspacePhase.FAILED
        ) {
            throw interrupted()
        }
        val request = scope.async(start = CoroutineStart.LAZY) { runCatching { block() } }
        listingRequests += request
        request.invokeOnCompletion { scope.launch { listingRequests.remove(request) } }
        try {
            request.start()
            return request.await().getOrThrow()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive() // caller cancellation stays cancellation
            throw interrupted() // owner cancellation leaves a usable Retry, not a stuck spinner
        } finally {
            request.cancel()
        }
    }

    // The same core serves listing and terminals. No caller may globally
    // suspend it behind another live controller's back.
    val terminalService: TerminalService =
        object : TerminalService by rawService {
            override suspend fun suspendConnections() {
                check(state.value.phase == WorkspacePhase.IDLE) {
                    "Disconnect all before recovering the shared connection boundary."
                }
                disconnectAll().join()
                check(state.value.phase == WorkspacePhase.IDLE) { state.value.error.orEmpty() }
            }
        }

    fun controller(key: WorkspaceKey): TerminalController? = controllers[key]

    fun uiBackgrounded() {
        energy.backgrounded(controllers.isNotEmpty())
        uiForeground = false
        controllers.values.toList().forEach { it.setPresentationForeground(false) }
        // Session-list requests also populate the shared transport pool. Only
        // idle browsing may release it; an open workspace owns its lifetime.
        if (state.value.phase == WorkspacePhase.IDLE) disconnectAll()
    }

    fun uiForegrounded() {
        energy.foregrounded()
        uiForeground = true
        controllers.values.toList().forEach { it.setPresentationForeground(true) }
    }

    private val notificationAccess = MutableStateFlow(false)
    /**
     * Whether Android shows the app's notifications, as the activity or the service last saw it.
     * Turning them on changes no workspace state, so the service watches this to post its
     * notification again.
     */
    val notificationsAllowed: StateFlow<Boolean> = notificationAccess

    fun notificationAccess(allowed: Boolean) {
        notificationAccess.value = allowed
    }

    /**
     * Durable collection admission, with the tile's saved [grid] and [commitGrid], which saves a
     * change to it. [recognizesPrograms] reads the Settings › Keyboard › Recognize programs switch
     * ([TileOwner.recognizesPrograms]).
     */
    fun open(
        host: SavedHost,
        sessionId: ULong,
        identity: SessionIdentity,
        windowId: ULong?,
        paneId: ULong?,
        tileId: String?,
        grid: TerminalGrid?,
        recognizesPrograms: () -> Boolean,
        commitGrid: suspend (TerminalGrid) -> Unit,
        commitBinding: suspend (TerminalBinding) -> Unit = {},
    ): TerminalController {
        val before = state.value
        check(before.phase != WorkspacePhase.STOPPING && before.phase != WorkspacePhase.FAILED) {
            "Disconnect cleanup must finish before reconnecting."
        }
        val key = WorkspaceKey(host.id, sessionId, windowId, tileId)
        controllers[key]?.let {
            check(recovering[key]?.identity == identity) {
                "Close the previous binding and choose a session again."
            }
            mutableState.value = before.copy(focused = key)
            it.updateHost(host)
            return it
        }
        lateinit var entry: RecoveryEntry
        val saveBinding = commitBinding
        val saveGrid = commitGrid
        val recognizes = recognizesPrograms
        val owner =
            object : TileOwner {
                override suspend fun commitBinding(binding: TerminalBinding) = saveBinding(binding)

                override suspend fun commitGrid(grid: TerminalGrid) = saveGrid(grid)

                override fun recognizesPrograms() = recognizes()

                override fun requestRecovery() = expedite(key, manual = true)

                override fun recoveryEnded(retryable: Boolean?) =
                    recoveryResult(key, entry, retryable)

                override fun outputDemandChanged() {
                    if (entry.controller.wantsOutput) expedite(key)
                    hostRecovery[entry.host]?.signal?.trySend(Unit)
                }
            }
        val controller =
            createController(
                host,
                sessionId,
                TileTarget(identity, windowId, paneId, grid),
                owner,
                energy.tile(tileId),
                terminalService,
                scope,
            )
        entry = RecoveryEntry(host.connectionOnly(), controller, identity.copy())
        controllers[key] = controller
        recovering[key] = entry
        controller.setPresentationForeground(uiForeground)
        controller.awaitFirstPresentation()
        observeNetwork()
        val starting = before.phase == WorkspacePhase.IDLE
        val next =
            before.copy(
                epoch = if (starting) before.epoch + 1 else before.epoch,
                phase = if (starting) WorkspacePhase.STARTING else before.phase,
                sessions = controllers.keys.toList(),
                focused = key,
                error = null,
            )
        mutableState.value = next
        if (starting) {
            try {
                foregroundOwner?.acknowledge(next.epoch) ?: startService(next.epoch)
            } catch (failure: Exception) {
                serviceStartFailed(next.epoch) // includes entries admitted by inline observers
                throw failure
            }
        } else if (next.phase == WorkspacePhase.RUNNING) {
            controller.start()
        }
        return controller
    }

    /** Called only after startForeground succeeds; stale starts cannot reopen Exit. */
    fun serviceStarted(epoch: Long): Boolean {
        val current = state.value
        if (epoch != current.epoch || current.phase != WorkspacePhase.STARTING) return false
        mutableState.value = current.copy(phase = WorkspacePhase.RUNNING)
        controllers.values.toList().forEach(TerminalController::start)
        recovering.values.filter { it.pending }.forEach { launchRecovery(it.host) }
        return true
    }

    fun serviceStartFailed(epoch: Long) {
        val current = state.value
        if (current.epoch != epoch || current.phase != WorkspacePhase.STARTING) return
        val rejected = controllers.values.toList()
        controllers.clear()
        stopRecovery()
        mutableState.value =
            WorkspaceState(
                epoch = epoch + 1,
                error = "Android could not start the foreground workspace. Try connecting again.",
            )
        rejected.forEach(TerminalController::close)
    }

    fun close(key: WorkspaceKey) {
        val controller = controllers.remove(key) ?: return
        recovering.remove(key)
        hostRecovery.values.toList().forEach { it.signal.trySend(Unit) }
        retiring += controller
        controller.close()
        val current = state.value
        mutableState.value =
            current.copy(
                sessions = controllers.keys.toList(),
                focused =
                    current.focused?.takeIf(controllers::containsKey)
                        ?: controllers.keys.lastOrNull(),
            )
        if (controllers.isEmpty()) disconnectAll()
        else
            scope.launch {
                controller.awaitClosed()
                retiring.remove(controller)
            }
    }

    fun disconnectAll(): Job {
        cleanup?.let { if (!it.isCompleted) return it }
        val current = state.value
        val requests = listingRequests.toList()
        val retries = recoveryJobs.toList()
        val closingControllers = (retiring + controllers.values).distinct()
        val worker =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    withTimeout(6_000) {
                        // The native calls are non-cancellable. Own their actual drain
                        // independently so the visible six-second deadline stays real,
                        // and retry cannot overlap a drain that is still running.
                        val active =
                            drain?.takeIf { !it.isCompleted }
                                ?: scope
                                    .async {
                                        runCatching {
                                            closingControllers.forEach {
                                                it.awaitReleasedConnections()
                                            }
                                            rawService.suspendConnections()
                                            requests.joinAll()
                                            retries.joinAll()
                                            closingControllers.forEach { it.awaitClosed() }
                                            // Close an entry racing the first native boundary. All
                                            // invalidated list/open jobs have now actually
                                            // finished;
                                            // detaching a late lease alone leaves its pooled SSH
                                            // live.
                                            if (
                                                requests.isNotEmpty() ||
                                                    retries.isNotEmpty() ||
                                                    closingControllers.isNotEmpty()
                                            )
                                                rawService.suspendConnections()
                                        }
                                    }
                                    .also { drain = it }
                        active.await().getOrThrow()
                        exitBarrier.await()
                    }
                    retiring.clear()
                    mutableState.value = WorkspaceState(epoch = state.value.epoch)
                } catch (failure: Exception) {
                    mutableState.value =
                        state.value.copy(
                            phase = WorkspacePhase.FAILED,
                            error = "Connections could not be closed safely. Retry Disconnect all.",
                        )
                    if (
                        failure is CancellationException && failure !is TimeoutCancellationException
                    )
                        throw failure
                }
            }
        cleanup = worker
        retiring += controllers.values
        controllers.clear()
        // Own the lazy worker and invalidate before inline observers re-enter.
        mutableState.value =
            WorkspaceState(epoch = current.epoch + 1, phase = WorkspacePhase.STOPPING)
        stopRecovery()
        requests.forEach { it.cancel() }
        retiring.toList().forEach(TerminalController::close)
        worker.start()
        return worker
    }

    fun serviceDestroyed(epoch: Long) {
        val current = state.value
        if (epoch == current.epoch && current.phase != WorkspacePhase.IDLE) disconnectAll()
    }
}
