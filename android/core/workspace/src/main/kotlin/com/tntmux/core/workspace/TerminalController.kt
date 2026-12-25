package com.tntmux.core.workspace

import android.util.Log
import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.TerminalWindow
import com.tntmux.core.connections.UnusableHostSettings
import com.tntmux.core.connections.credentialUnavailableMessage
import com.tntmux.core.connections.recoversByItself
import com.tntmux.core.connections.tailnetReach
import com.tntmux.core.connections.tmuxTooOldMessage
import com.tntmux.core.connections.userMessage
import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.input.typedMacroText
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedWindowSizing
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.WindowSizingMode
import com.tntmux.core.model.hasSameConnectionSettings
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.PaneSnapshot
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.SessionSnapshot
import com.tntmux.ffi.StructureEvent
import com.tntmux.ffi.StructureKind
import com.tntmux.ffi.TntmuxException
import com.tntmux.programs.PaneFacts
import com.tntmux.programs.PanePrograms
import com.tntmux.programs.ProgramPlugin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val MAX_RESNAPSHOT_ATTEMPTS = 8
// A backlog reseed waits at least this long after the last; a flood that outlasts
// the wait doubles it, up to the maximum.
private const val BACKLOG_RESEED_MIN_MS = 1_000L
private const val BACKLOG_RESEED_MAX_MS = 2_000L
private const val FLOW_CONTROL_SECONDS = 2u
private const val FLOW_CONTROL_SETTLE_MS = 600L
private const val FLOW_CONTROL_POLL_MS = 1_500L
private const val FLOW_CONTROL_PROBE_MIN_MS = 4_000L
private const val FLOW_CONTROL_PROBE_MAX_MS = 16_000L
private const val FLOW_CONTROL_STABLE_MS = 5_000L
internal const val RESUME_LOG_TAG = "TntmuxLifecycle"

/**
 * Per-tile layout context passed from the desktop so [TerminalController] can decide when to pin or
 * release tmux's `window-size` under [policy].
 */
data class TileSizingContext(
    val policy: SavedWindowSizing = SavedWindowSizing(),
    val focused: Boolean = true,
    val fullscreen: Boolean = false,
    val viewportAreaFraction: Float = 1f,
)

/** Loss of a selected target, including loss confirmed locally from a snapshot. */
internal fun targetLoss(error: Throwable): TargetLoss? =
    when (error) {
        is TntmuxException.TargetChanged,
        is TntmuxException.SessionNotFound -> TargetLoss.SESSION
        is TntmuxException.WindowGone -> TargetLoss.WINDOW
        else -> null
    }

/** What a failed or reconnecting tile's target lost, if it has gone. */
val TerminalUiState?.lostTarget: TargetLoss?
    get() = (this as? TerminalUiState.Failed)?.gone ?: (this as? TerminalUiState.Reconnecting)?.gone

/** The message a tile shows for a target that lost [loss]. */
internal fun goneMessage(loss: TargetLoss): String =
    when (loss) {
        TargetLoss.SESSION -> "This tmux session no longer exists."
        TargetLoss.WINDOW -> "This tmux window no longer exists."
    }

/**
 * Session lifetime belongs to the workspace, never to an Activity/ViewModel. The tile opens
 * [target] for its [owner], its panes' program plugins come from [plugins] ([programs]), and
 * [energy] counts its work (docs/energy.md, "What the app records"); the counters only record.
 */
class TerminalController(
    initialHost: SavedHost,
    val sessionId: ULong,
    target: TileTarget,
    private val owner: TileOwner,
    private val energy: TileEnergy,
    private val service: TerminalService,
    private val engineFactory: TerminalEngineFactory,
    plugins: List<ProgramPlugin>,
    suppliedScope: CoroutineScope,
    private val terminalDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    wallClockMillis: () -> Long = System::currentTimeMillis,
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    freshLiveReporter: (Long) -> Unit = { durationMillis ->
        Log.i(RESUME_LOG_TAG, "fresh-live duration_ms=$durationMillis")
    },
    private val detachDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val controllerJob = SupervisorJob(suppliedScope.coroutineContext[Job])
    private val tasks = CoroutineScope(suppliedScope.coroutineContext + controllerJob)
    private val cleanupJobs = mutableListOf<Job>()
    private var disposed = false
    private var started = false
    private val expectedIdentity = target.identity
    private var boundWindowId: ULong? = target.windowId
    private var boundPaneId: ULong? = target.paneId

    private var initialPaneId: ULong? = null
    private val paneEngines = linkedMapOf<ULong, TerminalEngine>()
    /** Snapshots installed so far: a size request skips its own reseed if one landed meanwhile. */
    private var snapshotInstalls = 0L
    private val mutableFrame = MutableStateFlow<TerminalWindowFrame?>(null)
    val frame: StateFlow<TerminalWindowFrame?> = mutableFrame
    val gridUpdate: StateFlow<GridUpdateState>
        get() = sizing.gridUpdate

    /** Whether this tile currently holds tmux's `window-size` pin on its bound window. */
    val windowPinned: StateFlow<Boolean>
        get() = sizing.pinned

    val paneEditMode: StateFlow<PaneEditMode>
        get() = paneEdits.mode

    val paneEditUpdate: StateFlow<GridUpdateState>
        get() = paneEdits.update

    private val mutableWindowSwitch = MutableStateFlow(GridUpdateState())
    val windowSwitch: StateFlow<GridUpdateState> = mutableWindowSwitch

    /**
     * What tmux says of each pane whose program it has reported, to [programs], under eventMutex.
     */
    private fun reportPrograms() =
        programs.report(
            paneCommands.mapValues { (pane, command) ->
                PaneFacts(
                    command.command,
                    paneTitles.value.getOrDefault(pane, ""),
                    command.inMode,
                    command.mode,
                )
            },
        )

    fun canEditPanes(mode: PaneEditMode) = paneEdits.canEdit(mode)

    fun setPaneEditMode(mode: PaneEditMode) = paneEdits.setMode(mode)

    fun resizeDivider(expected: TerminalWindowFrame, divider: UInt, cells: Int) =
        paneEdits.resizeDivider(expected, divider, cells)

    fun swapPanes(expected: TerminalWindowFrame, source: ULong, destination: ULong) =
        paneEdits.swapPanes(expected, source, destination)

    fun splitPane(beside: Boolean) = paneEdits.splitPane(beside)

    fun zoomPane() = paneEdits.zoomPane()

    private val mutableFocusError = MutableStateFlow<String?>(null)
    val focusError: StateFlow<String?> = mutableFocusError
    private val mutableBinding = MutableStateFlow<TerminalBinding?>(null)
    val binding: StateFlow<TerminalBinding?> = mutableBinding
    private val mutableWindows = MutableStateFlow<List<TerminalWindow>>(emptyList())
    val windows: StateFlow<List<TerminalWindow>> = mutableWindows
    private var shellTitlePanes = emptyMap<ULong, ULong?>()
    private val mutablePaneTitles = MutableStateFlow<Map<ULong, String>>(emptyMap())
    val paneTitles: StateFlow<Map<ULong, String>> = mutablePaneTitles
    /** Each known pane's program as tmux last reported it, under eventMutex; none until it does. */
    private var paneCommands = emptyMap<ULong, PaneCommand>()
    /**
     * This client's panes' programs, and their plugins (docs/program-plugins.md, "Detection,
     * overrides, and the title bar").
     */
    val programs = PanePrograms(plugins, owner::recognizesPrograms)
    private val mutableOutputSuspended = MutableStateFlow(false)
    val outputSuspended: StateFlow<Boolean> = mutableOutputSuspended
    @Volatile private var outputWanted = true
    val wantsOutput: Boolean
        get() = outputWanted

    private val presenters = mutableSetOf<Any>()
    private val mutablePresentationForeground = MutableStateFlow(true)
    val presentationForeground: StateFlow<Boolean> = mutablePresentationForeground
    private var outputRevision = 0L
    private var outputWorker: Job? = null
    private var pausedPanes: Set<ULong> = emptySet()
    private var flowControlJob: Job? = null
    private var flowControlPhase2 = false
    private var flowControlProbeDelayMs = FLOW_CONTROL_PROBE_MIN_MS
    private var flowControlLastResumeMs: Long? = null
    private var flowControlFailed = false
    private var flowControlContinueInFlight = false

    private enum class SizingOverride {
        NONE,
        PINNED,
        PASSIVE,
    }

    // Standalone controllers (without a desktop view feeding layout fractions) default to
    // ALWAYS_PINNED; DesktopPresentation feeds each desktop tile's SavedPreferences.windowSizing.
    private var sizingContext =
        TileSizingContext(policy = SavedWindowSizing(mode = WindowSizingMode.ALWAYS_PINNED))
    private var sizingOverride = SizingOverride.NONE
    private var offscreenReleaseJob: Job? = null
    private var offscreenReleaseArmedSeconds = 0
    private var sizingSyncJob: Job? = null

    private data class OutputBinding(private val connection: TerminalConnection, val window: ULong?)

    private var appliedOutput: OutputBinding? = null
    private val outputVisibility =
        OutputVisibility(tasks) { wanted ->
            outputWanted = wanted
            energy.visibility(wanted, presentationForeground.value)
            outputRevision++
            mutableOutputSuspended.value = true
            input.clearForFocus()
            if (wanted) {
                cancelOffscreenRelease()
            } else {
                cancelFlowControl(resetState = false)
                cancelSizingSync()
                if (
                    sizingOverride == SizingOverride.PINNED &&
                        sizingContext.policy.mode == WindowSizingMode.ADAPTIVE
                ) {
                    sizingOverride = SizingOverride.NONE
                }
            }
            owner.outputDemandChanged()
            reconcileOutput()
        }

    /**
     * Updates this tile's desktop sizing context (policy, focus, fullscreen, and visible share of
     * the screen). No-op when unchanged so steady-state frames allocate and do nothing.
     */
    fun updateSizingContext(context: TileSizingContext) {
        if (sizingContext == context) return
        val wasFocused = sizingContext.focused
        sizingContext = context
        if (
            sizingOverride == SizingOverride.PASSIVE &&
                ((!wasFocused && context.focused) || context.fullscreen)
        ) {
            sizingOverride = SizingOverride.NONE
        }
        reconcileSizingPolicy()
    }

    /** Explicitly pins the tile's tmux window to this tile's grid while foregrounded. */
    fun fitToTile() {
        if (routeClosed || !presentationForeground.value) return
        sizingOverride = SizingOverride.PINNED
        reconcileSizingPolicy()
    }

    /** Releases tmux's `window-size` pin so this tile passively follows tmux's window size. */
    fun followWindowSize() {
        if (routeClosed) return
        sizingOverride = SizingOverride.PASSIVE
        sizing.cancelResizeWork()
        reconcileSizingPolicy()
    }

    private fun shouldPinWindow(): Boolean {
        if (!presentationForeground.value) return false
        if (sizingContext.fullscreen) return true
        return when (sizingOverride) {
            SizingOverride.PINNED -> true
            SizingOverride.PASSIVE -> false
            SizingOverride.NONE ->
                when (sizingContext.policy.mode) {
                    WindowSizingMode.ALWAYS_PINNED -> true
                    WindowSizingMode.FOCUS_ONLY -> sizingContext.focused
                    WindowSizingMode.ADAPTIVE ->
                        if (outputWanted) {
                            sizing.leased ||
                                sizingContext.focused ||
                                sizingContext.viewportAreaFraction * 100f >=
                                    sizingContext.policy.minViewportAreaPercent
                        } else {
                            sizingContext.policy.offscreenReleaseSeconds > 0
                        }
                }
        }
    }

    private fun cancelOffscreenRelease() {
        offscreenReleaseJob?.cancel()
        offscreenReleaseJob = null
        offscreenReleaseArmedSeconds = 0
    }

    private fun cancelSizingSync() {
        sizingSyncJob?.cancel()
        sizingSyncJob = null
    }

    private fun wantsOffscreenReleaseTimer(): Boolean =
        presentationForeground.value &&
            !sizingContext.fullscreen &&
            sizingOverride == SizingOverride.NONE &&
            sizingContext.policy.mode == WindowSizingMode.ADAPTIVE &&
            sizingContext.policy.offscreenReleaseSeconds > 0

    private fun armOffscreenRelease(active: TerminalConnection) {
        val seconds = sizingContext.policy.offscreenReleaseSeconds
        if (offscreenReleaseJob != null && offscreenReleaseArmedSeconds == seconds) return
        cancelOffscreenRelease()
        val requestedGeneration = generation
        offscreenReleaseArmedSeconds = seconds
        lateinit var job: Job
        job =
            tasks.launch(start = CoroutineStart.LAZY) {
                try {
                    delay(seconds * 1_000L)
                    eventMutex.withLock {
                        if (
                            isCurrentConnection(requestedGeneration, active) &&
                                appliedOutput == OutputBinding(active, null) &&
                                wantsOffscreenReleaseTimer()
                        ) {
                            sizing.releaseHiddenSize(active)
                        }
                    }
                } finally {
                    if (offscreenReleaseJob === job) {
                        offscreenReleaseJob = null
                        offscreenReleaseArmedSeconds = 0
                    }
                }
            }
        offscreenReleaseJob = job
        job.start()
    }

    private fun reconcileSizingPolicy() {
        if (routeClosed || !snapshotInstalled) return
        val active = connection ?: return
        if (!presentationForeground.value || !outputWanted) {
            cancelSizingSync()
            if (sizing.leased) {
                if (wantsOffscreenReleaseTimer()) {
                    armOffscreenRelease(active)
                } else if (!shouldPinWindow()) {
                    cancelOffscreenRelease()
                    reconcileOutput()
                } else {
                    cancelOffscreenRelease()
                }
            }
            return
        }
        cancelOffscreenRelease()
        val wantPin = shouldPinWindow()
        if (wantPin == sizing.leased) return
        if (!wantPin) sizing.cancelResizeWork()
        cancelSizingSync()
        val requestedGeneration = generation
        lateinit var job: Job
        job =
            tasks.launch(start = CoroutineStart.LAZY) {
                try {
                    eventMutex.withLock {
                        if (!isCurrentConnection(requestedGeneration, active)) return@withLock
                        val windowId = boundWindowId ?: return@withLock
                        if (shouldPinWindow() && !sizing.leased) {
                            val visibilityRevision = outputRevision
                            val pinnedActual =
                                sizing.pinKnownWindow(requestedGeneration, active, windowId)
                            currentCoroutineContext().ensureActive()
                            if (!isCurrentConnection(requestedGeneration, active)) return@withLock
                            if (
                                pinnedActual != null &&
                                    !outputSuspended.value &&
                                    appliedOutput == OutputBinding(active, windowId) &&
                                    sizing.confirmLivePin(frame.value?.grid, pinnedActual)
                            ) {
                                return@withLock
                            }
                            val snapshot = active.snapshot()
                            if (
                                installSnapshot(
                                    snapshot,
                                    requestedGeneration,
                                    active,
                                    visibilityRevision,
                                    if (pinnedActual != null) ReseedReason.SIZE
                                    else ReseedReason.VISIBILITY,
                                )
                            ) {
                                publishSnapshotLive()
                            }
                        } else if (!shouldPinWindow() && sizing.leased) {
                            sizing.cancelResizeWork()
                            sizing.releaseHiddenSize(active)
                            currentCoroutineContext().ensureActive()
                            if (isCurrentConnection(requestedGeneration, active)) {
                                sizing.claimWindow(requestedGeneration, active, windowId)
                            }
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    val loss = targetLoss(error)
                    if (isCurrentConnection(requestedGeneration, active)) {
                        publishConnectionFailure(
                            requestedGeneration,
                            active,
                            loss?.let(::goneMessage) ?: "Terminal sizing failed.",
                            retryable = recoversByItself(error),
                            gone = loss,
                        )
                    }
                } finally {
                    if (sizingSyncJob === job) sizingSyncJob = null
                }
            }
        sizingSyncJob = job
        job.start()
    }

    /**
     * Visibility changes never detach the session. While the app is in the foreground, window
     * sizing follows [SavedWindowSizing] (holding or timing out off-screen pins without live
     * `SIGWINCH` churn). When the app moves to the background, all off-screen timers cancel
     * immediately and pinned sizes are released to tmux's other clients after output is paused.
     */
    fun setPresentationForeground(foreground: Boolean) {
        mutablePresentationForeground.value = foreground
        if (!foreground) {
            cancelOffscreenRelease()
            cancelSizingSync()
            if (sizingOverride == SizingOverride.PINNED) sizingOverride = SizingOverride.NONE
            cancelFlowControl(resetState = false)
        }
        updatePresentation()
        // An already-hidden foreground tile kept its pin; release it immediately on backgrounding.
        if (!foreground && sizing.leased) reconcileOutput()
        else if (foreground) reconcileSizingPolicy()
    }

    /**
     * A collection tile wants no output, so its recovery attaches nothing, until something presents
     * it. A cold open then attaches only the tiles it shows, as a background restart does.
     */
    internal fun awaitFirstPresentation() {
        if (presenters.isEmpty()) outputVisibility.hide()
    }

    fun showPresentation(token: Any) {
        presenters += token
        updatePresentation()
    }

    fun hidePresentation(token: Any) {
        presenters -= token
        updatePresentation()
    }

    /** Some of this tile is covered or off-screen (the desktop's exposure test). */
    fun setPartiallyExposed(partial: Boolean) = energy.partiallyExposed(partial)

    private val mutableOutputRate = MutableStateFlow<Int?>(null)

    /** This tile's output cap while nobody watches it, or null at the full rate. */
    val outputRate: StateFlow<Int?> = mutableOutputRate

    /**
     * Caps this tile's output at [fps] while nobody watches it (TileFrameRates), or lifts the cap.
     * Main thread.
     */
    fun setOutputRate(fps: Int?) {
        if (fps == mutableOutputRate.value) return
        mutableOutputRate.value = fps
        engines().forEach { it.setOutputLimit(fps) }
        energy.reduced(fps != null)
    }

    private fun updatePresentation() {
        // Before the visibility update, whose callback may run synchronously.
        energy.presentation(presenters, presentationForeground.value)
        outputVisibility.update(presenters.isNotEmpty(), presentationForeground.value)
        if (appliedOutput == null) reconcileOutput()
    }

    private fun reconcileOutput() {
        if (
            outputWorker?.isActive == true ||
                routeClosed ||
                connection == null ||
                !snapshotInstalled
        )
            return
        outputWorker = tasks.launch {
            var attempted: TerminalConnection? = null
            var attemptedGeneration = generation
            try {
                eventMutex.withLock {
                    while (!routeClosed && snapshotInstalled) {
                        val active = connection ?: break
                        val requestedGeneration = generation
                        attempted = active
                        attemptedGeneration = requestedGeneration
                        val wanted = outputWanted
                        val revision = outputRevision
                        val target = if (wanted) boundWindowId ?: break else null
                        if (!wanted) {
                            val binding = OutputBinding(active, null)
                            if (appliedOutput != binding) {
                                active.setOutputWindow(null)
                                currentCoroutineContext().ensureActive()
                                if (!isCurrentConnection(requestedGeneration, active)) break
                                appliedOutput = binding
                            }
                            mutableOutputSuspended.value = true
                            if (revision != outputRevision) continue
                            if (sizing.leased) {
                                if (!shouldPinWindow()) {
                                    cancelOffscreenRelease()
                                    sizing.releaseHiddenSize(active)
                                    if (revision != outputRevision) continue
                                } else if (wantsOffscreenReleaseTimer()) {
                                    armOffscreenRelease(active)
                                }
                            }
                            break
                        }
                        val binding = OutputBinding(active, target)
                        val unchanged = appliedOutput == binding
                        if (unchanged && !outputSuspended.value) break
                        // Pin (or passively claim) the window BEFORE revealing output so reveal
                        // runs one capture at the target size with zero live SIGWINCH flood.
                        val wantPin = shouldPinWindow()
                        val needsPinBeforeOutput = wantPin && !sizing.leased
                        val prePinned =
                            if (needsPinBeforeOutput) {
                                val pinned =
                                    sizing.pinKnownWindow(requestedGeneration, active, target!!) !=
                                        null
                                currentCoroutineContext().ensureActive()
                                if (!isCurrentConnection(requestedGeneration, active)) break
                                if (revision != outputRevision) continue
                                pinned
                            } else {
                                if (!wantPin && !sizing.leased) {
                                    sizing.claimWindow(requestedGeneration, active, target!!)
                                    currentCoroutineContext().ensureActive()
                                    if (!isCurrentConnection(requestedGeneration, active)) break
                                    if (revision != outputRevision) continue
                                }
                                true
                            }
                        // Even a coalesced hide/reveal may have dropped deltas locally.
                        // An unchanged remote subscription is not a fresh local baseline.
                        val snapshot =
                            when {
                                !prePinned -> active.snapshot()
                                unchanged -> active.snapshot()
                                else -> active.setOutputWindow(target)
                            }
                        currentCoroutineContext().ensureActive()
                        if (!isCurrentConnection(requestedGeneration, active)) break
                        if (prePinned) appliedOutput = binding
                        if (wanted && outputWanted && revision == outputRevision) {
                            // The paused interval is deliberately absent, not a delta gap.
                            // Replace once at the core's resume watermark before enabling input.
                            if (
                                installSnapshot(
                                    snapshot,
                                    requestedGeneration,
                                    active,
                                    revision,
                                    ReseedReason.VISIBILITY,
                                )
                            ) {
                                if (revision != outputRevision) continue
                                // This worker only enters from an installed snapshot.
                                // Other snapshot paths drain before releasing this mutex;
                                // new callbacks remain queued, not in beforeSnapshot.
                                publishSnapshotLive()
                            } else break
                        }
                        if (!outputWanted || appliedOutput?.window == null)
                            mutableOutputSuspended.value = true
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val loss = targetLoss(error)
                attempted?.let { active ->
                    publishConnectionFailure(
                        attemptedGeneration,
                        active,
                        loss?.let(::goneMessage)
                            ?: if (recoversByItself(error))
                                "Terminal refresh failed. Retrying when visible."
                            else "Terminal refresh failed.",
                        retryable = recoversByItself(error),
                        gone = loss,
                    )
                }
            } finally {
                outputWorker = null
            }
        }
    }

    private val host = initialHost
    /** Tailscale sign-in links by host; this tile's host has one while its login waits. */
    val signIns: StateFlow<Map<SignInHost, String>>
        get() = service.signIns

    val signInHost: SignInHost
        get() = host.signInHost

    private var generation = 0L
        set(value) {
            field = value
            paneEdits.reset()
            mutableWindowSwitch.value = GridUpdateState()
        }

    private var attachJob: Job? = null
    private var connection: TerminalConnection? = null
    /** The connection while one is open, for a one-shot tmux edit (TmuxManagement.kt). */
    val liveConnection: TerminalConnection?
        get() = connection

    private var paneId: ULong? = null
    private var lastSequence: ULong? = null
    private val mutableInstalled = MutableStateFlow(false)
    /** Whether a snapshot is installed: a wait on [canSelectWindow] wakes when it changes. */
    val installed: StateFlow<Boolean> = mutableInstalled
    private var snapshotInstalled: Boolean
        get() = mutableInstalled.value
        set(value) {
            mutableInstalled.value = value
        }

    private var resyncGeneration: Long? = null
    private var resyncAgain = false
    private var backlogCooldown: Job? = null
    private var backlogGeneration = Long.MIN_VALUE
    private var backlogInterval = BACKLOG_RESEED_MIN_MS
    /** A backlog reseed is deferred: output until it is skipped, not parsed. */
    private var skippingOutput = false
    private var routeClosed = false
    private val beforeSnapshot = ArrayDeque<InboundEvent>()
    private var beforeSnapshotBytes = 0
    private var beforeSnapshotEvents = 0
    private var beforeSnapshotOverflow = false

    /** Whether [selectWindow] would take a window it lists now. */
    fun canSelectWindow(): Boolean =
        !outputSuspended.value &&
            mutableState.value is TerminalUiState.Live &&
            snapshotInstalled &&
            !routeClosed &&
            !windowSwitch.value.pending &&
            !gridUpdate.value.pending &&
            !paneEditUpdate.value.pending &&
            paneEditMode.value == PaneEditMode.NONE

    /** Rebind this tile without reopening the session's shared SSH/control owner. */
    fun selectWindow(id: ULong): Boolean {
        if (!canSelectWindow() || windows.value.none { it.id == id }) return false
        if (id == boundWindowId) return true
        val active = connection ?: return false
        val requestedGeneration = generation
        mutableWindowSwitch.value = GridUpdateState(pending = true)
        input.clearForFocus()
        tasks.launch {
            var committed = false
            try {
                eventMutex.withLock {
                    if (!isCurrentConnection(requestedGeneration, active) || !snapshotInstalled)
                        return@withLock
                    val visibilityRevision = outputRevision
                    val snapshot = active.snapshot()
                    currentCoroutineContext().ensureActive()
                    if (!isCurrentConnection(requestedGeneration, active)) return@withLock
                    checkTarget(snapshot)
                    val window =
                        snapshot.windows.firstOrNull { it.id == id }
                            ?: error("That window is no longer available. Choose another window.")
                    val pane =
                        window.panes
                            .filter { it.visible }
                            .minWithOrNull(compareBy<PaneSnapshot>({ it.y }, { it.x }, { it.id }))
                            ?: error("That window has no visible pane.")
                    val binding = TerminalBinding(id, pane.id)
                    // Admission arbitrates duplicate owners and persists before releasing
                    // the old pin. Failed saves leave the original terminal fully usable.
                    owner.commitBinding(binding)
                    committed = true
                    // A preceding send may fail while disk I/O is suspended. The
                    // durable choice is recovery intent even if that connection died;
                    // only presentation and remote commands require the old generation.
                    boundWindowId = id
                    boundPaneId = pane.id
                    currentCoroutineContext().ensureActive()
                    if (!isCurrentConnection(requestedGeneration, active)) return@withLock
                    mutableBinding.value = binding
                    cancelFlowControl(resetState = true)
                    cancelOffscreenRelease()
                    cancelSizingSync()
                    if (sizingOverride == SizingOverride.PASSIVE)
                        sizingOverride = SizingOverride.NONE
                    snapshotInstalled = false
                    sizing.unpin(active)
                    currentCoroutineContext().ensureActive()
                    if (!isCurrentConnection(requestedGeneration, active)) return@withLock
                    sizing.endLease(active)
                    // The existing grid intent preserves both text size and tile geometry.
                    // installSnapshot owns the new lease even if acquisition is uncertain.
                    if (
                        installSnapshot(
                            snapshot,
                            requestedGeneration,
                            active,
                            visibilityRevision,
                            ReseedReason.WINDOW_SWITCH,
                        )
                    ) {
                        if (!drainBeforeSnapshot(requestedGeneration))
                            resnapshot(requestedGeneration)
                        else publishSnapshotLive()
                    }
                }
            } catch (_: WindowSelectionRedirected) {
                // Another tile won admission; collection focus changed, this one did not.
            } catch (error: CancellationException) {
                if (committed)
                    publishConnectionFailure(
                        requestedGeneration,
                        active,
                        "Window selection was interrupted. Retry to resume the selected window.",
                    )
                throw error
            } catch (error: Exception) {
                if (isCurrentConnection(requestedGeneration, active)) {
                    val loss = targetLoss(error)
                    if (
                        committed ||
                            loss != null ||
                            (error is TntmuxException.RetryableTransport && recoversByItself(error))
                    )
                        publishConnectionFailure(
                            requestedGeneration,
                            active,
                            loss?.let(::goneMessage) ?: "The selected window could not be opened.",
                            retryable = recoversByItself(error),
                            gone = loss,
                        )
                    else
                        mutableWindowSwitch.value =
                            GridUpdateState(
                                error =
                                    if (error is TntmuxException) tmuxEditFailure(error)
                                    else
                                        error.message
                                            ?: "Window selection could not be saved. Retry.",
                            )
                }
            } finally {
                if (requestedGeneration == generation && mutableWindowSwitch.value.pending)
                    mutableWindowSwitch.value = GridUpdateState()
            }
        }
        return true
    }

    /**
     * One step of the tile menu's Bigger or Smaller text: [bigger] asks for fewer cells in the same
     * bounds ([TerminalGrid.stepped]). It steps from the grid still to be sent, else the one shown,
     * so steps add up through the debounce and follow another client's resize; only while a resize
     * could follow.
     */
    fun stepText(bigger: Boolean) {
        if (sizing.stepText(bigger) && presentationForeground.value) {
            sizingOverride = SizingOverride.PINNED
        }
    }

    /**
     * Fullscreen sends [grid] in place of the saved grid without saving it, re-pinning it across
     * reconnects and window switches; null sends the saved grid again. Either waits while the tile
     * isn't Live or is editing panes, and is sent once it's Live and done editing.
     */
    fun presentGrid(grid: TerminalGrid?) {
        if (grid != null && sizingOverride == SizingOverride.PASSIVE) {
            sizingOverride = SizingOverride.NONE
        }
        sizing.presentGrid(grid)
    }

    /** Called only after the collection has durably committed a handle edit. */
    fun applySavedGridIntent(grid: TerminalGrid) {
        if (presentationForeground.value) sizingOverride = SizingOverride.PINNED
        sizing.applySavedGridIntent(grid)
    }

    fun retryGrid() = sizing.retryGrid()

    fun focusPane(id: ULong) {
        if (mutableState.value !is TerminalUiState.Live || windowSwitch.value.pending) return
        if (
            id == paneId || frame.value!!.panes.none { it.snapshot.id == id && it.snapshot.visible }
        )
            return
        setPaneEditMode(PaneEditMode.NONE)
        val requestedGeneration = generation
        tasks.launch {
            eventMutex.withLock {
                if (
                    requestedGeneration != generation ||
                        mutableState.value !is TerminalUiState.Live ||
                        windowSwitch.value.pending
                )
                    return@withLock
                val frame = frame.value!!
                if (frame.panes.none { it.snapshot.id == id && it.snapshot.visible }) {
                    return@withLock
                }
                val binding = TerminalBinding(frame.id, id)
                try {
                    owner.commitBinding(binding)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    mutableFocusError.value =
                        "Pane focus could not be saved. Tap the pane to retry."
                    return@withLock
                }
                if (requestedGeneration != generation || routeClosed) return@withLock
                paneId = id
                boundPaneId = id
                mutableBinding.value = binding
                shellTitlePanes = shellTitlePanes + (frame.id to id)
                mutableWindows.value =
                    windows.value.map {
                        if (it.id == frame.id) it.copy(shellTitle = paneTitles.value[id].orEmpty())
                        else it
                    }
                mutableFocusError.value = null
                input.clearForFocus()
                val live = mutableState.value as TerminalUiState.Live
                mutableState.value =
                    live.copy(
                        paneId = id,
                        paused = id in pausedPanes,
                        flowControl = currentFlowControlStatus(),
                    )
            }
        }
    }

    suspend fun recoverAttempt(
        preflightFailure: Throwable? = null,
        attemptStartedAtMillis: Long = monotonicMillis(),
    ) = recovery.attempt(preflightFailure, attemptStartedAtMillis)

    fun recoveryWaiting(retry: AutoRetry) = recovery.waiting(retry)

    fun recoveryAttempting() = recovery.attempting()

    private val mutableState = MutableStateFlow<TerminalUiState>(TerminalUiState.Attaching)
    val state: StateFlow<TerminalUiState> = mutableState

    private val inbound = BoundedInboundBuffer()
    private val inboundSignal = Channel<Unit>(Channel.CONFLATED)
    private val eventMutex = Mutex()
    private val inputBuffer = BoundedInputBuffer()
    private val input =
        TerminalInput(
            energy,
            inputBuffer,
            object : TerminalInput.Route {
                override val live: Boolean
                    get() = mutableState.value is TerminalUiState.Live && !routeClosed

                override val editing: Boolean
                    get() = paneEditMode.value != PaneEditMode.NONE || windowSwitch.value.pending

                override val outputSuspended: Boolean
                    get() = this@TerminalController.outputSuspended.value

                override val generation: Long
                    get() = this@TerminalController.generation

                override val connection: TerminalConnection?
                    get() = this@TerminalController.connection

                override val focusedPane: ULong?
                    get() = paneId

                override fun shows(pane: ULong) =
                    frame.value?.panes?.any { it.snapshot.id == pane } == true

                override fun enterGapMillis(pane: ULong) =
                    programs.plugin(pane)?.enterGapMillis ?: 0

                override fun onInputSent(pane: ULong) {
                    if (pane in pausedPanes) triggerImmediateFlowControlResume()
                }

                override fun fail(
                    generation: Long,
                    connection: TerminalConnection,
                    message: String,
                    retryable: Boolean,
                ) = publishConnectionFailure(generation, connection, message, retryable = retryable)
            },
        )

    private val sizing =
        WindowSizing(
            target.grid,
            tasks,
            object : WindowSizing.Tile {
                override val live: Boolean
                    get() = mutableState.value is TerminalUiState.Live

                override val snapshotInstalled: Boolean
                    get() = this@TerminalController.snapshotInstalled

                override val editingPanes: Boolean
                    get() = paneEditMode.value != PaneEditMode.NONE || paneEditUpdate.value.pending

                override val switchingWindow: Boolean
                    get() = windowSwitch.value.pending

                override val generation: Long
                    get() = this@TerminalController.generation

                override val connection: TerminalConnection?
                    get() = this@TerminalController.connection

                override val routeClosed: Boolean
                    get() = this@TerminalController.routeClosed

                override val outputWanted: Boolean
                    get() = this@TerminalController.outputWanted

                override val presentationForeground: Boolean
                    get() = this@TerminalController.presentationForeground.value

                override val boundWindowId: ULong?
                    get() = this@TerminalController.boundWindowId

                override val canAcquirePin: Boolean
                    get() = outputWanted && shouldPinWindow()

                override val frameGrid: TerminalGrid?
                    get() = frame.value?.grid

                override val snapshotInstalls: Long
                    get() = this@TerminalController.snapshotInstalls

                override suspend fun commitGrid(grid: TerminalGrid) = owner.commitGrid(grid)

                override fun isCurrentConnection(generation: Long, connection: TerminalConnection) =
                    this@TerminalController.isCurrentConnection(generation, connection)

                override suspend fun reseed(generation: Long, needed: () -> Boolean) {
                    eventMutex.withLock { if (needed()) resnapshot(generation, ReseedReason.SIZE) }
                }

                override fun fail(
                    generation: Long,
                    connection: TerminalConnection,
                    message: String,
                    retryable: Boolean,
                    gone: TargetLoss?,
                ) =
                    publishConnectionFailure(
                        generation,
                        connection,
                        message,
                        retryable = retryable,
                        gone = gone,
                    )
            },
        )

    private val paneEdits =
        PaneEdits(
            tasks,
            object : PaneEdits.Tile {
                override val live: Boolean
                    get() = mutableState.value is TerminalUiState.Live

                override val snapshotInstalled: Boolean
                    get() = this@TerminalController.snapshotInstalled

                override val outputSuspended: Boolean
                    get() = this@TerminalController.outputSuspended.value

                override val resizing: Boolean
                    get() = gridUpdate.value.pending

                override val switchingWindow: Boolean
                    get() = windowSwitch.value.pending

                override val frame: TerminalWindowFrame?
                    get() = this@TerminalController.frame.value

                override val focusedPane: ULong?
                    get() = paneId

                override val generation: Long
                    get() = this@TerminalController.generation

                override val connection: TerminalConnection?
                    get() = this@TerminalController.connection

                override fun isCurrentConnection(generation: Long, connection: TerminalConnection) =
                    this@TerminalController.isCurrentConnection(generation, connection)

                override fun focusPane(pane: ULong) = this@TerminalController.focusPane(pane)

                override suspend fun <T> withWindowRequest(block: suspend () -> T): T =
                    sizing.withWindowRequest(block)

                override suspend fun refresh(generation: Long) {
                    eventMutex.withLock { resnapshot(generation, ReseedReason.PANE_EDIT) }
                }

                override fun sendDeferredFit() = sizing.sendDeferredFit()

                override fun clearForFocus() = input.clearForFocus()
            },
        )

    private val recovery =
        TileRecovery(
            owner,
            wallClockMillis,
            monotonicMillis,
            freshLiveReporter,
            object : TileRecovery.Tile {
                override val disposed: Boolean
                    get() = this@TerminalController.disposed

                override val started: Boolean
                    get() = this@TerminalController.started

                override val routeClosed: Boolean
                    get() = this@TerminalController.routeClosed

                override val connected: Boolean
                    get() = connection != null

                override var state: TerminalUiState
                    get() = mutableState.value
                    set(value) {
                        val hadClosedStale =
                            (mutableState.value as? TerminalUiState.Closed)?.stale != null
                        mutableState.value = value
                        if (hadClosedStale && value !is TerminalUiState.Closed) clearEngines()
                    }

                override suspend fun attach(preflightFailure: Throwable?) {
                    this@TerminalController.attach(preflightFailure = preflightFailure)
                    attachJob?.join()
                }
            },
        )

    private val initialEngine: TerminalEngine = engineFactory.create { bytes ->
        if (initialPaneId == null || initialPaneId == paneId) input.offerKeys(bytes)
    }
    val engine: TerminalEngine
        get() = paneEngines[paneId] ?: initialEngine

    private fun engines(): List<TerminalEngine> = (paneEngines.values + initialEngine).distinct()

    private fun clearEngines() {
        engines().forEach { it.clear() }
    }

    var attachAttemptCount: Int = 0
        private set

    var lastResumeDurationMillis: Long? = null
        private set

    // ast-grep-ignore: kotlin-test-hook -- held bytes: bounded, and none once its connection ends
    val retainedInboundBytesForTesting: Int
        get() = inbound.retainedBytes + beforeSnapshotBytes

    // ast-grep-ignore: kotlin-test-hook -- held bytes: bounded, and none once its connection ends
    val retainedInputBytesForTesting: Int
        get() = inputBuffer.retainedBytes

    init {
        tasks.launch { consumeEvents() }
        tasks.launch { input.consume() }
        watchKeysScreen(tasks)
    }

    fun start() {
        if (started || disposed) return
        started = true
        recovery.request()
    }

    fun updateHost(updated: SavedHost) {
        if (disposed) return
        if (updated == host) return
        // Presentation metadata (a name, a title bar color) is not part of the
        // SSH binding, and nothing here reads it, so an attach in flight still
        // goes Live.
        if (updated.hasSameConnectionSettings(host)) return
        recovery.invalidateTarget()
        publishFailure(
            generation,
            "Host settings changed. Choose a session again.",
            waitsForChoice = true,
        )
    }

    fun retry() {
        if (disposed || !started) return
        recovery.request()
    }

    fun acceptHostKey() {
        val prompt = mutableState.value as? TerminalUiState.TrustPrompt ?: return
        if (attachJob != null) return
        val requestedGeneration = generation
        lateinit var worker: Job
        worker =
            tasks.launch(start = CoroutineStart.LAZY) {
                try {
                    service.acceptHostKey(prompt.contact)
                    if (requestedGeneration != generation || routeClosed) return@launch
                    attachJob = null
                    attach()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    if (requestedGeneration == generation) {
                        mutableState.value =
                            TerminalUiState.Failed("The host key could not be pinned safely.")
                    }
                } finally {
                    if (attachJob === worker) attachJob = null
                }
            }
        // Own the decision before observers can synchronously react to state.
        attachJob = worker
        mutableState.value = TerminalUiState.Attaching
        worker.start()
    }

    fun cancelHostKey() {
        if (mutableState.value is TerminalUiState.TrustPrompt) {
            mutableState.value =
                TerminalUiState.Failed("Connection cancelled. No host key was pinned.")
        }
    }

    fun toggleModifier(modifier: TerminalModifier, lock: Boolean) {
        if (paneEditMode.value == PaneEditMode.NONE && !windowSwitch.value.pending)
            engine.toggleModifier(modifier, lock)
    }

    fun pressExtraKey(key: ExtraKey) {
        if (input.takesInput) engine.dispatch(key)
    }

    fun pasteFromClipboard(readText: () -> String?): PasteRequestResult {
        // The platform clipboard is privacy-sensitive on modern Android.
        // Check liveness before invoking the reader, then let paste() check it
        // again in case the reader synchronously re-enters lifecycle code.
        if (!input.takesInput) return PasteRequestResult.NOT_LIVE
        return paste(readText())
    }

    fun paste(text: String?): PasteRequestResult = input.offerText(text, engine.useBracketedPaste)

    /**
     * The keyboard's multi-line [text] as a bracketed paste, to send after its keys, unless the
     * program turned them off.
     */
    fun bracketedPaste(text: String): (() -> PasteRequestResult)? =
        if (engine.useBracketedPaste) ({ input.offerText(text, bracketed = true) }) else null

    /**
     * A macro key's [text], typed rather than pasted: never bracketed, and a line break is Enter.
     */
    fun typeMacro(text: String): PasteRequestResult =
        input.offerText(typedMacroText(text), bracketed = false)

    fun continuePane() {
        mutableState.value as? TerminalUiState.Live ?: return
        if (pausedPanes.isEmpty()) return
        val targets = pausedPanes.toList()
        val active = connection!!
        val requestedGeneration = generation
        cancelFlowControl(resetState = false)
        flowControlFailed = false
        flowControlPhase2 = false
        flowControlProbeDelayMs = FLOW_CONTROL_PROBE_MIN_MS
        flowControlLastResumeMs = monotonicMillis()
        flowControlContinueInFlight = true
        publishFlowControlState()
        flowControlJob = tasks.launch {
            try {
                for (pane in targets) {
                    active.continuePane(pane)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                publishConnectionFailure(
                    requestedGeneration,
                    active,
                    "Terminal output could not be resumed.",
                    retryable = recoversByItself(error),
                )
                return@launch
            }
            // If tmux does not resume promptly after manual Resume, fall back into Phase 2
            // recovery rather than stranding the tile silently without a pill.
            delay(FLOW_CONTROL_SETTLE_MS)
            flowControlContinueInFlight = false
            flowControlPhase2 = true
            publishFlowControlState()
            runFlowControlPhase2(requestedGeneration, active)
        }
    }

    private fun currentFlowControlStatus(): FlowControlStatus =
        when {
            pausedPanes.isEmpty() -> FlowControlStatus.NONE
            flowControlFailed -> FlowControlStatus.FAILED
            flowControlPhase2 -> FlowControlStatus.THROTTLED
            else -> FlowControlStatus.RECOVERING
        }

    private fun publishFlowControlState() {
        val live = mutableState.value as? TerminalUiState.Live ?: return
        val paused = live.paneId in pausedPanes
        val status = currentFlowControlStatus()
        if (live.paused != paused || live.flowControl != status) {
            mutableState.value = live.copy(paused = paused, flowControl = status)
        }
    }

    private fun canRecoverFlowControl(): Boolean =
        outputWanted &&
            !outputSuspended.value &&
            snapshotInstalled &&
            pausedPanes.isNotEmpty() &&
            !flowControlFailed

    private fun cancelFlowControl(resetState: Boolean) {
        flowControlJob?.cancel()
        flowControlJob = null
        if (resetState) {
            pausedPanes = emptySet()
            flowControlPhase2 = false
            flowControlProbeDelayMs = FLOW_CONTROL_PROBE_MIN_MS
            flowControlLastResumeMs = null
            flowControlFailed = false
            flowControlContinueInFlight = false
        }
    }

    private fun triggerImmediateFlowControlResume() {
        if (!canRecoverFlowControl() || flowControlContinueInFlight) return
        flowControlProbeDelayMs = FLOW_CONTROL_PROBE_MIN_MS
        cancelFlowControl(resetState = false)
        reconcileFlowControl(immediateProbe = true)
    }

    private fun reconcileFlowControl(immediateProbe: Boolean = false) {
        if (!canRecoverFlowControl()) {
            cancelFlowControl(resetState = false)
            return
        }
        if (flowControlJob != null) return
        val active = connection!!
        val requestedGeneration = generation
        flowControlJob = tasks.launch {
            runFlowControlRecovery(requestedGeneration, active, immediateProbe)
        }
    }

    private suspend fun runFlowControlRecovery(
        requestedGeneration: Long,
        active: TerminalConnection,
        immediateProbe: Boolean,
    ) {
        try {
            if (!flowControlPhase2) {
                if (!immediateProbe) delay(FLOW_CONTROL_SETTLE_MS)
                probeContinuePausedPanes(active)
                // If tmux resumes promptly, the resulting snapshot clears pausedPanes and cancels
                // this job. If the pane stays paused past the settle window, switch to Phase 2.
                delay(FLOW_CONTROL_SETTLE_MS)
                flowControlContinueInFlight = false
                flowControlPhase2 = true
                publishFlowControlState()
            } else {
                publishFlowControlState()
                if (immediateProbe) {
                    probeContinuePausedPanes(active)
                    delay(FLOW_CONTROL_SETTLE_MS)
                    flowControlContinueInFlight = false
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            handleFlowControlError(requestedGeneration, active, error)
            return
        }
        runFlowControlPhase2(requestedGeneration, active)
    }

    private suspend fun runFlowControlPhase2(
        requestedGeneration: Long,
        active: TerminalConnection,
    ) {
        try {
            var previousSignature = paneSeedSignature()
            while (true) {
                val probeAfter = flowControlProbeDelayMs
                var elapsed = 0L
                var settled = false
                while (elapsed < probeAfter) {
                    val step = minOf(FLOW_CONTROL_POLL_MS, probeAfter - elapsed)
                    delay(step)
                    elapsed += step
                    if (elapsed < probeAfter) {
                        val nextSignature = refreshPausedPanesOnce(requestedGeneration, active)
                        if (nextSignature == previousSignature) {
                            settled = true
                            break
                        }
                        previousSignature = nextSignature
                    }
                }
                // Advance backoff before probing so a rapid resume-and-repause cycle preserves it.
                flowControlProbeDelayMs =
                    if (settled) FLOW_CONTROL_PROBE_MIN_MS
                    else (flowControlProbeDelayMs * 2).coerceAtMost(FLOW_CONTROL_PROBE_MAX_MS)
                probeContinuePausedPanes(active)
                delay(FLOW_CONTROL_SETTLE_MS)
                flowControlContinueInFlight = false
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            handleFlowControlError(requestedGeneration, active, error)
        }
    }

    private fun handleFlowControlError(
        requestedGeneration: Long,
        active: TerminalConnection,
        error: Exception,
    ) {
        if (!isCurrentConnection(requestedGeneration, active)) return
        flowControlJob = null
        val loss = targetLoss(error)
        if (loss != null || (error is TntmuxException && recoversByItself(error))) {
            publishConnectionFailure(
                requestedGeneration,
                active,
                loss?.let(::goneMessage) ?: "Terminal output could not be resumed.",
                retryable = recoversByItself(error),
                gone = loss,
            )
        } else {
            flowControlFailed = true
            flowControlContinueInFlight = false
            publishFlowControlState()
        }
    }

    private suspend fun probeContinuePausedPanes(active: TerminalConnection) {
        flowControlLastResumeMs = monotonicMillis()
        flowControlContinueInFlight = true
        for (pane in pausedPanes.toList()) {
            active.continuePane(pane)
        }
    }

    private fun paneSeedSignature(): List<Pair<ULong, Int>> =
        frame.value!!
            .panes
            .filter { it.snapshot.id in pausedPanes }
            .map { pane ->
                var hash = pane.snapshot.cursor.hashCode()
                for (row in pane.snapshot.seedRows) {
                    hash = 31 * hash + row.contentHashCode()
                }
                pane.snapshot.id to hash
            }

    private suspend fun refreshPausedPanesOnce(
        requestedGeneration: Long,
        active: TerminalConnection,
    ): List<Pair<ULong, Int>> {
        eventMutex.withLock {
            val visibilityRevision = outputRevision
            var latest: SessionSnapshot? = null
            for (pane in pausedPanes.toList()) {
                latest = active.refreshPausedPane(pane)
            }
            if (
                installSnapshot(
                    latest!!,
                    requestedGeneration,
                    active,
                    visibilityRevision,
                    ReseedReason.FLOW_CONTROL,
                )
            ) {
                publishSnapshotLive()
            }
        }
        return paneSeedSignature()
    }

    /** Exits any active tmux mode on the pane taking keys (`copy-mode -q`). */
    fun exitPaneMode() {
        val current = mutableState.value as? TerminalUiState.Live ?: return
        val paneId = current.paneId
        if (programs.panes.value.facts[paneId]?.inMode != true) return
        val active = connection ?: return
        val requestedGeneration = generation
        tasks.launch {
            try {
                active.exitPaneMode(paneId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                publishConnectionFailure(
                    requestedGeneration,
                    active,
                    "Couldn't exit tmux mode.",
                    retryable = recoversByItself(error),
                )
            }
        }
    }

    internal fun closeRoute() {
        if (routeClosed) return
        routeClosed = true
        recovery.close()
        generation += 1
        cancelAttachWork()
        cancelFlowControl(resetState = true)
        cancelOffscreenRelease()
        cancelSizingSync()
        sizing.cancelResizeWork()
        connection?.let(::detachConnection)
        connection = null
        snapshotInstalled = false
        pendingLiveState = null
        resyncGeneration = null
        resyncAgain = false
        clearBeforeSnapshot()
        activateGeneration()
        input.clear()
        clearEngines()
    }

    fun close() {
        if (disposed) return
        disposed = true
        energy.closed()
        closeRoute()
        mutableState.value = TerminalUiState.Closed(CloseReason.DETACHED)
        activateGeneration()
        inboundSignal.close()
        input.close()
        engines().forEach { it.close() }
        controllerJob.cancel()
    }

    suspend fun awaitClosed() {
        controllerJob.join()
        cleanupJobs.forEach { it.join() }
    }

    /**
     * Release already-owned windows before shutting down the shared transport. Late non-cancellable
     * opens are still drained by awaitClosed after that boundary.
     */
    internal suspend fun awaitReleasedConnections() {
        cleanupJobs.toList().forEach { it.join() }
    }

    private fun detachConnection(owned: TerminalConnection) {
        // Native detach/destroy must not block Android's main thread. Cleanup
        // survives owner cancellation; awaitClosed joins it after late opens.
        cleanupJobs.removeAll { it.isCompleted }
        val window = sizing.endLease(owned)
        cleanupJobs +=
            tasks.launch(NonCancellable + detachDispatcher) {
                try {
                    if (window != null) sizing.release(owned, window)
                } finally {
                    owned.detach()
                }
            }
    }

    private fun cancelAttachWork() {
        val owned = attachJob
        attachJob = null
        owned?.cancel()
    }

    private fun attach(preflightFailure: Throwable? = null) {
        if (!started || routeClosed || attachJob != null) return
        val requestedGeneration = ++generation
        activateGeneration()
        snapshotInstalled = false
        pendingLiveState = null
        val reconnecting = recovery.stale
        val listener = listenerFor(requestedGeneration)
        lateinit var worker: Job
        worker =
            tasks.launch(start = CoroutineStart.LAZY) {
                var unownedConnection: TerminalConnection? = null
                try {
                    attachAttemptCount += 1
                    preflightFailure?.let { throw it }
                    // FFI open is intentionally cancellation-resistant because a
                    // blocking native call cannot be interrupted safely. Assign
                    // ownership inside the same non-cancellable section so a
                    // successful lease can never be discarded by withContext's
                    // prompt-cancellation handoff.
                    withContext(kotlinx.coroutines.NonCancellable) {
                        unownedConnection =
                            service.openChecked(
                                host,
                                sessionId,
                                expectedIdentity,
                                listener,
                            )
                    }
                    val opened = checkNotNull(unownedConnection)
                    if (!isCurrent(requestedGeneration)) {
                        detachConnection(opened)
                        unownedConnection = null
                        return@launch
                    }
                    connection = opened
                    unownedConnection = null
                    opened.enableFlowControl(FLOW_CONTROL_SECONDS)
                    if (!isCurrentConnection(requestedGeneration, opened)) return@launch
                    eventMutex.withLock {
                        val visibilityRevision = outputRevision
                        if (
                            installSnapshot(
                                opened.snapshot(),
                                requestedGeneration,
                                opened,
                                visibilityRevision,
                                ReseedReason.attach(reconnecting),
                            )
                        ) {
                            if (drainBeforeSnapshot(requestedGeneration)) {
                                publishSnapshotLive()
                            } else {
                                resnapshot(requestedGeneration)
                            }
                        }
                    }
                } catch (error: CancellationException) {
                    unownedConnection?.let(::detachConnection)
                    currentCoroutineContext().ensureActive()
                    if (isCurrent(requestedGeneration)) {
                        publishFailure(
                            requestedGeneration,
                            "Connection attempt was interrupted.",
                            retryable = true,
                        )
                    } else throw error
                } catch (error: TntmuxException.HostKeyUnknown) {
                    publishHostKeyState(
                        requestedGeneration,
                        TerminalUiState.TrustPrompt(error.contact),
                    )
                } catch (error: TntmuxException.HostKeyMismatch) {
                    publishHostKeyState(
                        requestedGeneration,
                        TerminalUiState.HardFail(
                            host = error.host,
                            port = error.port,
                            algorithm = error.algorithm,
                            expected = error.expected,
                            presented = error.got,
                        ),
                    )
                } catch (error: TntmuxException.HostKeyRevoked) {
                    publishHostKeyState(
                        requestedGeneration,
                        TerminalUiState.HardFail(
                            host = error.host,
                            port = error.port,
                            algorithm = error.algorithm,
                            expected = emptyList(),
                            presented = error.fingerprint,
                            revoked = true,
                        ),
                    )
                } catch (_: TntmuxException.HostKeySource) {
                    publishFailure(
                        requestedGeneration,
                        "The host trust store could not be verified.",
                    )
                } catch (_: TntmuxException.Auth) {
                    publishFailure(requestedGeneration, "SSH authentication failed.")
                } catch (error: TntmuxException.CredentialUnavailable) {
                    publishFailure(
                        requestedGeneration,
                        credentialUnavailableMessage(host, error.lost),
                        retryable = recoversByItself(error),
                    )
                } catch (_: TntmuxException.CheckReauth) {
                    // Its link has gone with its login: `Retry` asks for a new one, which the tile
                    // then offers.
                    publishFailure(requestedGeneration, SIGN_IN_UNFINISHED)
                } catch (error: TntmuxException.Connect) {
                    publishFailure(
                        requestedGeneration,
                        tailnetReach(host, "The host could not be reached."),
                        retryable = recoversByItself(error),
                    )
                } catch (error: TntmuxException.RetryableTransport) {
                    publishFailure(
                        requestedGeneration,
                        tailnetReach(host, "The host connection was lost."),
                        retryable = recoversByItself(error),
                    )
                } catch (_: TntmuxException.TargetChanged) {
                    publishFailure(
                        requestedGeneration,
                        goneMessage(TargetLoss.SESSION),
                        gone = TargetLoss.SESSION,
                    )
                } catch (_: TntmuxException.WindowGone) {
                    publishFailure(
                        requestedGeneration,
                        goneMessage(TargetLoss.WINDOW),
                        gone = TargetLoss.WINDOW,
                    )
                } catch (_: TntmuxException.SessionNotFound) {
                    publishFailure(
                        requestedGeneration,
                        goneMessage(TargetLoss.SESSION),
                        gone = TargetLoss.SESSION,
                    )
                } catch (_: TntmuxException.TmuxMissing) {
                    publishFailure(
                        requestedGeneration,
                        SessionFailureKind.TMUX_MISSING.userMessage(),
                    )
                } catch (error: TntmuxException.TmuxTooOld) {
                    publishFailure(
                        requestedGeneration,
                        tmuxTooOldMessage(error.found),
                    )
                } catch (_: TntmuxException.Closed) {
                    // The core refuses every open until the workspace's cleanup confirms its last
                    // suspension, so an automatic retry can't help: the tile waits for the user.
                    publishFailure(
                        requestedGeneration,
                        "Connections could not be suspended safely.",
                    )
                } catch (error: UnusableHostSettings) {
                    // A host that needs an edit, such as an SSH-key host without its key, says what
                    // it needs, and waits.
                    publishFailure(requestedGeneration, error.message!!, retryable = false)
                } catch (error: Exception) {
                    publishFailure(
                        requestedGeneration,
                        "The terminal could not be attached.",
                        retryable = recoversByItself(error),
                    )
                } finally {
                    if (attachJob === worker) attachJob = null
                }
            }
        attachJob = worker
        // State observers may react inline: own the attach before its publication.
        if (reconnecting != null) {
            recovery.showStale(reconnecting, inFlight = true)
        } else {
            val hadClosedStale = (mutableState.value as? TerminalUiState.Closed)?.stale != null
            mutableState.value = TerminalUiState.Attaching
            if (hadClosedStale) clearEngines()
        }
        if (!routeClosed && attachJob === worker) worker.start()
    }

    private fun listenerFor(requestedGeneration: Long): TerminalListener =
        object : TerminalListener {
            override fun onPaneDelta(
                paneId: ULong,
                sequence: ULong,
                bytes: ByteArray,
                previousSequence: ULong,
            ) {
                energy.output(bytes.size)
                if (!outputWanted) return
                enqueueInbound(
                    InboundEvent.Delta(
                        generation = requestedGeneration,
                        paneId = paneId,
                        firstSequence = sequence,
                        lastSequence = sequence,
                        // The listener owns the array (TerminalListener): kept, not copied again.
                        chunks = listOf(bytes),
                        eventCount = 1,
                        previousSequence = previousSequence,
                    ),
                )
            }

            override fun onStructure(
                sequence: ULong,
                event: StructureEvent,
                previousSequence: ULong,
            ) {
                enqueueInbound(
                    InboundEvent.Structure(
                        requestedGeneration,
                        sequence,
                        event,
                        previousSequence,
                    ),
                )
            }

            override fun onPaneTitle(
                sequence: ULong,
                paneId: ULong,
                title: String,
                previousSequence: ULong,
            ) {
                enqueueInbound(
                    InboundEvent.Subscription(
                        requestedGeneration,
                        sequence,
                        paneId,
                        title,
                        previousSequence,
                    ),
                )
            }

            override fun onPaneCommand(
                sequence: ULong,
                paneId: ULong,
                command: PaneCommand,
                previousSequence: ULong,
            ) {
                enqueueInbound(
                    InboundEvent.Subscription(
                        requestedGeneration,
                        sequence,
                        paneId,
                        previousSequence = previousSequence,
                        command = command,
                    ),
                )
            }

            override fun onResyncRequired(latestSequence: ULong?) {
                enqueueInbound(InboundEvent.Resync(requestedGeneration, latestSequence))
            }

            override fun onClosed(reason: CloseReason) {
                enqueueInbound(InboundEvent.Closed(requestedGeneration, reason))
            }
        }

    private fun enqueueInbound(event: InboundEvent) {
        // A hidden lease needs only lifetime notifications. Resume carries a fresh
        // watermark, so ignored sibling events cannot cause gap-triggered reseeds.
        if (!outputWanted && event !is InboundEvent.Closed) return
        inbound.offer(event)
        inboundSignal.trySend(Unit)
    }

    private fun activateGeneration() {
        inbound.activate(generation)
        engines().forEach { it.activateWriteGeneration(generation) }
    }

    private suspend fun consumeEvents() {
        for (ignored in inboundSignal) {
            while (true) {
                val event = inbound.poll() ?: break
                eventMutex.withLock {
                    if (event.generation != generation || routeClosed) return@withLock
                    if (outputSuspended.value && event !is InboundEvent.Closed) return@withLock
                    if (!snapshotInstalled && event !is InboundEvent.Closed) {
                        bufferBeforeSnapshot(event)
                        return@withLock
                    }
                    applyEvent(event)
                }
            }
        }
    }

    private suspend fun applyEvent(event: InboundEvent) {
        when (event) {
            is InboundEvent.Closed -> {
                energy.disconnected(event.reason)
                if (event.reason == CloseReason.TRANSPORT_LOST) {
                    publishConnectionFailure(
                        event.generation,
                        connection,
                        tailnetReach(host, "The host connection was lost."),
                        allowMissingConnection = true,
                        retryable = true,
                    )
                    return
                }
                recovery.failed(retryable = false)
                if (recovery.stale != null) {
                    publishConnectionFailure(
                        requestedGeneration = event.generation,
                        active = connection,
                        message = closeFailureMessage(event.reason),
                        allowMissingConnection = true,
                    )
                    return
                }
                val closedStale = recovery.staleOnFailure()
                generation += 1
                cancelAttachWork()
                cancelFlowControl(resetState = true)
                cancelOffscreenRelease()
                cancelSizingSync()
                sizing.cancelResizeWork()
                connection?.let(::detachConnection)
                connection = null
                snapshotInstalled = false
                pendingLiveState = null
                resyncGeneration = null
                resyncAgain = false
                clearBeforeSnapshot()
                mutableState.value = TerminalUiState.Closed(event.reason, closedStale)
                activateGeneration()
                input.clear()
                if (closedStale == null) clearEngines()
            }
            // A resync the installed snapshot (or the events accepted after
            // it, each chained to its predecessor) already covers is stale: on tmux 3.8
            // a resumed pane's resync can arrive just after its fresh seed.
            is InboundEvent.Resync ->
                if (!event.coveredBy(lastSequence)) {
                    if (event.backlog) reseedBacklog(event.generation)
                    else if (flowControlContinueInFlight || pausedPanes.isNotEmpty())
                        resnapshot(event.generation, ReseedReason.FLOW_CONTROL)
                    else resnapshot(event.generation)
                }
            is InboundEvent.Delta -> {
                // Adjacent callbacks can straddle a just-installed watermark.
                // Each chunk is one sequenced delta: discard only its old prefix.
                val watermark = lastSequence ?: return
                if (event.lastSequence <= watermark) return
                val skip =
                    if (event.firstSequence <= watermark)
                        (watermark - event.firstSequence + 1u).toInt()
                    else 0
                val previous =
                    if (skip == 0) event.previousSequence
                    else event.firstSequence + skip.toULong() - 1u
                if (!acceptSequence(previous, event.lastSequence, event) || skippingOutput) return
                val target = paneEngines[event.paneId] ?: engine.takeIf { event.paneId == paneId }
                if (target != null) {
                    withContext(terminalDispatcher) {
                        for (index in skip until event.chunks.size) {
                            target.writeIfGeneration(event.generation, event.chunks[index])
                        }
                    }
                }
            }
            is InboundEvent.Structure -> {
                if (!acceptSequence(event.previousSequence, event.sequence, event)) return
                if (
                    event.event.kind == StructureKind.WINDOW_RENAMED &&
                        event.event.name != null &&
                        windows.value.any { it.id == event.event.windowId }
                ) {
                    mutableWindows.value =
                        windows.value.map { window ->
                            if (window.id == event.event.windowId)
                                window.copy(name = event.event.name!!)
                            else window
                        }
                    return
                }
                // Every window lease shares this session's event stream. Events about
                // other windows cannot invalidate this window's grid or native
                // parser; still account for their sequence above.
                if (aboutOtherWindows(event.event)) {
                    if (event.event.kind == StructureKind.WINDOW_CLOSE) {
                        mutableWindows.value =
                            windows.value.filterNot { it.id == event.event.windowId }
                    }
                    return
                }
                if (event.event.kind == StructureKind.PANE_PAUSED) {
                    val pausedId = event.event.paneId
                    if (pausedId != null) {
                        val rapidRepause =
                            flowControlLastResumeMs?.let {
                                monotonicMillis() - it < FLOW_CONTROL_STABLE_MS
                            } == true
                        if (rapidRepause) {
                            flowControlPhase2 = true
                        } else if (!flowControlPhase2) {
                            flowControlProbeDelayMs = FLOW_CONTROL_PROBE_MIN_MS
                        }
                        pausedPanes = pausedPanes + pausedId
                        flowControlFailed = false
                        publishFlowControlState()
                        reconcileFlowControl()
                        return
                    }
                }
                if (event.event.kind == StructureKind.PANE_CONTINUED) {
                    resnapshot(event.generation, ReseedReason.FLOW_CONTROL)
                    return
                }
                resnapshot(event.generation, ReseedReason.STRUCTURE)
            }
            is InboundEvent.Subscription -> {
                if (!acceptSequence(event.previousSequence, event.sequence, event)) return
                event.command?.let { command ->
                    // Only a pane the snapshot knows: one that has gone never comes back from
                    // metadata.
                    if (event.paneId in paneTitles.value) {
                        paneCommands = paneCommands + (event.paneId to command)
                        reportPrograms()
                    }
                    return
                }
                val title = event.title!!
                if (event.paneId in paneTitles.value) {
                    mutablePaneTitles.value = paneTitles.value + (event.paneId to title)
                    reportPrograms()
                }
                mutableWindows.value =
                    windows.value.map { window ->
                        if (shellTitlePanes[window.id] == event.paneId)
                            window.copy(shellTitle = title)
                        else window
                    }
            }
        }
    }

    /**
     * Output arrived faster than this tile parses it (the inbound byte bound overflowed): reseed
     * from a fresh capture, which replays far faster than that backlog, at most once per
     * [backlogInterval]. A flood that outlasts the interval doubles it (to [BACKLOG_RESEED_MAX_MS])
     * and skips its output until the deferred reseed replaces it, so a sustained flood costs a
     * bounded reseed rate; tmux pauses that output meanwhile, so the core does not receive it
     * either. The interval runs from the end of a reseed, and a new connection starts afresh.
     */
    private suspend fun reseedBacklog(requestedGeneration: Long) {
        if (backlogGeneration != requestedGeneration) {
            backlogCooldown?.cancel()
            backlogCooldown = null
            backlogInterval = BACKLOG_RESEED_MIN_MS
            backlogGeneration = requestedGeneration
        }
        if (backlogCooldown?.isActive == true) {
            if (!skippingOutput) {
                skippingOutput = true
                backlogInterval = (backlogInterval * 2).coerceAtMost(BACKLOG_RESEED_MAX_MS)
                // The deferred reseed's snapshot continues it with a fresh capture. Awaited
                // under the event lock, so the core sees it before any later snapshot.
                connection
                    ?.takeIf { requestedGeneration == generation }
                    ?.let { active ->
                        try {
                            active.skipOutput()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // Output keeps flowing, and this controller still skips it.
                        }
                    }
            }
            return
        }
        resnapshot(requestedGeneration)
        val interval = backlogInterval
        // A backlog replayed inside that reseed may have started one already.
        backlogCooldown?.cancel()
        backlogCooldown = tasks.launch {
            delay(interval)
            backlogCooldown = null
            if (skippingOutput)
                enqueueInbound(InboundEvent.Resync(requestedGeneration, backlog = true))
            else backlogInterval = BACKLOG_RESEED_MIN_MS
        }
    }

    /**
     * A session-wide structure event that changes nothing this window lease shows but its window
     * list: other windows' layouts and closes, the session's current window (the list marks none; a
     * lease follows its own window), and pause or continue of panes outside this window. A new
     * window still reseeds, since only a snapshot gives its name and place.
     */
    private fun aboutOtherWindows(event: StructureEvent): Boolean =
        when (event.kind) {
            StructureKind.LAYOUT_CHANGE,
            StructureKind.WINDOW_CLOSE -> event.windowId != null && event.windowId != boundWindowId
            StructureKind.SESSION_WINDOW_CHANGED -> true
            StructureKind.PANE_PAUSED,
            StructureKind.PANE_CONTINUED ->
                event.paneId != null && event.paneId !in paneEngines.keys
            else -> false
        }

    /**
     * A window lease gets no other window's pane output, so sequences can skip: an event is missing
     * only when the one delivered before it is newer than what this baseline holds.
     */
    private suspend fun acceptSequence(
        previousSequence: ULong,
        lastEventSequence: ULong,
        event: InboundEvent,
    ): Boolean {
        val last = lastSequence ?: return false
        if (lastEventSequence <= last) return false
        if (previousSequence > last) {
            // The overflow that deferred a backlog reseed dropped events; that reseed
            // replaces them.
            if (skippingOutput) {
                lastSequence = lastEventSequence
                return false
            }
            bufferBeforeSnapshot(event)
            resnapshot(event.generation)
            return false
        }
        lastSequence = lastEventSequence
        return true
    }

    private suspend fun resnapshot(
        requestedGeneration: Long,
        reason: ReseedReason = ReseedReason.RESYNC,
    ) {
        if (resyncGeneration == requestedGeneration) {
            resyncAgain = true
            return
        }
        if (!snapshotInstalled) return
        val active = connection ?: return
        resyncGeneration = requestedGeneration
        try {
            repeat(MAX_RESNAPSHOT_ATTEMPTS) {
                resyncAgain = false
                snapshotInstalled = false
                val visibilityRevision = outputRevision
                if (
                    !installSnapshot(
                        active.snapshot(),
                        requestedGeneration,
                        active,
                        visibilityRevision,
                        reason,
                    )
                )
                    return
                val drained = drainBeforeSnapshot(requestedGeneration)
                if (drained && !resyncAgain) {
                    publishSnapshotLive()
                    return
                }
            }
            throw IllegalStateException("terminal event stream could not reach a stable baseline")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val loss = targetLoss(error)
            publishConnectionFailure(
                requestedGeneration,
                active,
                loss?.let(::goneMessage) ?: "Terminal output could not be resynchronized.",
                retryable = recoversByItself(error),
                gone = loss,
            )
        } finally {
            if (resyncGeneration == requestedGeneration) resyncGeneration = null
            resyncAgain = false
        }
    }

    private suspend fun installSnapshot(
        suppliedSnapshot: SessionSnapshot,
        requestedGeneration: Long,
        active: TerminalConnection,
        visibilityRevision: Long,
        reason: ReseedReason,
    ): Boolean {
        var snapshot = suppliedSnapshot
        var snapshotRevision = visibilityRevision
        currentCoroutineContext().ensureActive()
        if (!isCurrentConnection(requestedGeneration, active)) return false
        checkTarget(snapshot)
        var window =
            if (boundWindowId != null) {
                snapshot.windows.firstOrNull { it.id == boundWindowId }
                    ?: throw TntmuxException.WindowGone(RetryClass.NEEDS_USER)
            } else snapshot.windows.firstOrNull { it.active } ?: snapshot.windows.firstOrNull()
        if (window != null) {
            val wantPin = outputWanted && shouldPinWindow()
            val needsClaim = outputWanted && !wantPin && !sizing.isClaimed(active)
            val justPinned =
                if (!sizing.leased) {
                    if (wantPin || needsClaim || boundWindowId == null) {
                        val focus =
                            window.panes
                                .filter { it.visible }
                                .let { panes ->
                                    panes.firstOrNull { it.id == boundPaneId }
                                        ?: panes.minWithOrNull(
                                            compareBy<PaneSnapshot>({ it.y }, { it.x }, { it.id }),
                                        )
                                } ?: throw IllegalStateException("Window has no visible pane")
                        // Binding admission also arbitrates linked copies before a pin or claim.
                        owner.commitBinding(TerminalBinding(window.id, focus.id))
                        currentCoroutineContext().ensureActive()
                        if (!isCurrentConnection(requestedGeneration, active)) return false
                    }
                    if (wantPin) {
                        sizing.pinWindow(requestedGeneration, active, window) ?: return false
                        true
                    } else {
                        if (needsClaim) {
                            sizing.claimWindow(requestedGeneration, active, window.id)
                            currentCoroutineContext().ensureActive()
                            if (!isCurrentConnection(requestedGeneration, active)) return false
                        }
                        false
                    }
                } else false
            val target = OutputBinding(active, window.id.takeIf { outputWanted })
            val bindingOutput = appliedOutput != target
            val nextRevision = outputRevision
            val refreshed =
                when {
                    bindingOutput -> active.setOutputWindow(target.window)
                    justPinned -> active.snapshot()
                    else -> null
                }
            if (refreshed != null) {
                currentCoroutineContext().ensureActive()
                if (!isCurrentConnection(requestedGeneration, active)) return false
                if (
                    refreshed.identity != suppliedSnapshot.identity ||
                        refreshed.sessionId != sessionId
                ) {
                    throw TntmuxException.TargetChanged(RetryClass.NEEDS_USER)
                }
                if (bindingOutput) appliedOutput = target
                snapshotRevision = nextRevision
                snapshot = refreshed
                val currentWindowId = window.id
                window =
                    snapshot.windows.firstOrNull { it.id == currentWindowId }
                        ?: throw TntmuxException.WindowGone(RetryClass.NEEDS_USER)
            }
            // Pause output above BEFORE releasing window sizing on background hide so the resize
            // never triggers a live SIGWINCH flood; foreground hides keep the pin.
            if (!outputWanted && !presentationForeground.value) {
                sizing.releaseHiddenSize(active)
            } else {
                sizing.confirmPendingPin(snapshot)?.let { window = it }
            }
        }
        val pane =
            window
                ?.panes
                ?.filter { it.visible }
                ?.let { panes ->
                    panes.firstOrNull { it.id == boundPaneId }
                        ?: panes.minWithOrNull(
                            compareBy<PaneSnapshot>({ it.y }, { it.x }, { it.id }),
                        )
                } ?: throw IllegalStateException("session snapshot has no pane")
        val prepared = linkedMapOf<TerminalEngine, TerminalBaseline>()
        try {
            val items = window.panes
            val targets = items.map { item ->
                item to
                    paneEngines.getOrPut(item.id) {
                        if (paneEngines.isEmpty()) initialEngine.also { initialPaneId = item.id }
                        else
                            engineFactory
                                .create { bytes -> if (paneId == item.id) input.offerKeys(bytes) }
                                .also {
                                    it.activateWriteGeneration(generation)
                                    it.setOutputLimit(outputRate.value)
                                }
                    }
            }
            withContext(terminalDispatcher + kotlinx.coroutines.NonCancellable) {
                for ((item, target) in targets) {
                    prepared[target] = target.prepare(item)
                }
            }
            // Same-dispatcher NonCancellable work need not check cancellation
            // on return. A canceled owner must never publish its late result.
            currentCoroutineContext().ensureActive()
            val binding = TerminalBinding(window.id, pane.id)
            if (binding != mutableBinding.value) owner.commitBinding(binding)
            currentCoroutineContext().ensureActive()
            if (!isCurrentConnection(requestedGeneration, active)) {
                prepared.forEach { (target, baseline) -> target.discard(baseline) }
                prepared.clear()
                return false
            }
            // Close callbacks can arrive while snapshot/prepare is suspended,
            // but their consumer waits for eventMutex. Commit only while that
            // generation is still open, atomically with close enqueueing.
            val published =
                inbound.publishIfOpen(requestedGeneration) {
                    var accepted = true
                    val iterator = prepared.iterator()
                    while (iterator.hasNext()) {
                        val (target, baseline) = iterator.next()
                        if (!target.publish(baseline)) accepted = false
                        iterator.remove()
                    }
                    accepted
                }
            if (published == null)
                prepared.forEach { (target, baseline) -> target.discard(baseline) }
            prepared.clear()
            if (published != true) return false
            energy.reseed(reason, snapshotBytes(items))
        } catch (error: Throwable) {
            prepared.forEach { (target, baseline) -> target.discard(baseline) }
            throw error
        }
        paneId = pane.id
        boundWindowId = window.id
        boundPaneId = pane.id
        val gone = paneEngines.keys - window.panes.map { it.id }.toSet()
        gone.forEach { id ->
            paneEngines.remove(id)?.let { if (it !== initialEngine) it.close() else it.clear() }
        }
        mutableFrame.value =
            TerminalWindowFrame(
                window.id,
                window.grid(),
                window.panes.mapNotNull { item ->
                    paneEngines[item.id]?.let { TerminalPane(item, it) }
                },
                window.layoutToken,
                window.dividers,
            )
        mutableBinding.value = TerminalBinding(window.id, pane.id)
        mutablePaneTitles.value =
            snapshot.windows.flatMap { it.panes }.associate { it.id to it.title }
        paneCommands =
            snapshot.windows
                .flatMap { it.panes }
                .mapNotNull { pane ->
                    pane.command?.let { pane.id to PaneCommand(it.command, it.inMode, it.mode) }
                }
                .toMap()
        reportPrograms()
        shellTitlePanes =
            snapshot.windows.associate { item ->
                item.id to
                    item.panes
                        .filter { it.visible }
                        .let { visible ->
                            (visible.firstOrNull { it.id == boundPaneId }
                                    ?: visible.minWithOrNull(
                                        compareBy<PaneSnapshot>({ it.y }, { it.x }, { it.id }),
                                    ))
                                ?.id
                        }
            }
        mutableWindows.value =
            snapshot.windows.map {
                TerminalWindow(it.id, it.name, paneTitles.value[shellTitlePanes[it.id]].orEmpty())
            }
        lastSequence = snapshot.watermark
        snapshotInstalled = true
        skippingOutput = false
        snapshotInstalls++
        installedOutputRevision = snapshotRevision
        pausedPanes = window.panes.filter { it.paused }.mapTo(linkedSetOf()) { it.id }
        if (pausedPanes.isEmpty()) {
            cancelFlowControl(resetState = false)
            flowControlPhase2 = false
            flowControlFailed = false
            flowControlContinueInFlight = false
        } else {
            flowControlContinueInFlight = false
        }
        pendingLiveState =
            TerminalUiState.Live(
                sessionName = snapshot.sessionName.ifBlank { host.address },
                paneId = pane.id,
                paused = pane.paused,
                flowControl = currentFlowControlStatus(),
            )
        return true
    }

    private var pendingLiveState: TerminalUiState.Live? = null
    private var installedOutputRevision = 0L

    private fun publishSnapshotLive() {
        pendingLiveState?.let { live ->
            // The install left the output bound to the window it installed, for the visibility of
            // its revision, so the output is current while that revision is.
            mutableOutputSuspended.value =
                !outputWanted || installedOutputRevision != outputRevision
            val reconnecting = recovery.stale
            val durationMillis = recovery.resume(outputSuspended.value)
            if (durationMillis != null) {
                lastResumeDurationMillis = durationMillis
            }
            energy.live(outputSuspended.value, reconnecting)
            mutableState.value = live
            reconcileFlowControl()
            sizing.sendPending()
            recovery.live(durationMillis)
        }
        pendingLiveState = null
        // A hide/reveal may have arrived while a non-cancellable native capture
        // was in flight. Reconcile its latest demand without replaying old input.
        reconcileOutput()
    }

    private suspend fun drainBeforeSnapshot(requestedGeneration: Long): Boolean {
        if (beforeSnapshotOverflow) {
            clearBeforeSnapshot()
            return false
        }
        val pending = beforeSnapshot.toList()
        clearBeforeSnapshot()
        for (event in pending) {
            if (event.generation == requestedGeneration && event.generation == generation)
                applyEvent(event)
        }
        return !beforeSnapshotOverflow
    }

    private fun bufferBeforeSnapshot(event: InboundEvent) {
        if (beforeSnapshotOverflow) return
        val nextBytes = beforeSnapshotBytes.toLong() + event.retainedBytes
        val nextEvents = beforeSnapshotEvents.toLong() + event.eventCount
        if (nextBytes > EVENT_BYTE_CAPACITY || nextEvents > EVENT_CAPACITY) {
            clearBeforeSnapshot()
            beforeSnapshotOverflow = true
            return
        }
        val last = beforeSnapshot.lastOrNull()
        var retained = true
        if (last is InboundEvent.Delta && event is InboundEvent.Delta && last.canMerge(event)) {
            beforeSnapshot.removeLast()
            beforeSnapshot.addLast(last.merge(event))
        } else if (event !is InboundEvent.Resync) {
            beforeSnapshot.addLast(event)
        } else {
            val pending = beforeSnapshot.indexOfFirst { it is InboundEvent.Resync }
            if (pending < 0) {
                beforeSnapshot.addLast(event)
            } else {
                beforeSnapshot[pending] =
                    (beforeSnapshot[pending] as InboundEvent.Resync).merge(event)
                retained = false
            }
        }
        if (retained) {
            beforeSnapshotBytes = nextBytes.toInt()
            beforeSnapshotEvents = nextEvents.toInt()
        }
    }

    private fun clearBeforeSnapshot() {
        beforeSnapshot.clear()
        beforeSnapshotBytes = 0
        beforeSnapshotEvents = 0
        beforeSnapshotOverflow = false
    }

    fun dispatchMouseInput(
        target: ULong,
        expectedGeneration: Long,
        bytes: ByteArray,
        release: Boolean,
    ): Boolean = input.offerMouse(target, expectedGeneration, bytes, release)

    private fun publishFailure(
        requestedGeneration: Long,
        message: String,
        retryable: Boolean = false,
        gone: TargetLoss? = null,
        waitsForChoice: Boolean = false,
    ) {
        publishConnectionFailure(
            requestedGeneration = requestedGeneration,
            active = connection,
            message = message,
            allowMissingConnection = true,
            retryable = retryable,
            gone = gone,
            waitsForChoice = waitsForChoice,
        )
    }

    private fun publishConnectionFailure(
        requestedGeneration: Long,
        active: TerminalConnection?,
        message: String,
        allowMissingConnection: Boolean = false,
        retryable: Boolean = false,
        gone: TargetLoss? = null,
        waitsForChoice: Boolean = false,
    ) {
        if (requestedGeneration != generation || routeClosed) return
        val failedConnection = connection
        if (!allowMissingConnection && (active == null || failedConnection !== active)) return
        if (active != null && failedConnection != null && failedConnection !== active) return
        val stale = recovery.staleOnFailure()
        generation += 1
        cancelAttachWork()
        cancelFlowControl(resetState = true)
        cancelOffscreenRelease()
        cancelSizingSync()
        sizing.cancelResizeWork()
        connection = null
        paneId = null
        lastSequence = null
        snapshotInstalled = false
        pendingLiveState = null
        resyncGeneration = null
        resyncAgain = false
        clearBeforeSnapshot()
        activateGeneration()
        input.clear()
        sizing.forgetDimensions()
        failedConnection?.let(::detachConnection)
        // A failure the workspace retries says so at once, until its next attempt is known.
        val retry = if (retryable) AutoRetry() else null
        if (stale == null) {
            mutableState.value = TerminalUiState.Failed(message, retry, gone, waitsForChoice)
            clearEngines()
        } else {
            recovery.reconnect(stale, message, retry, gone, waitsForChoice)
        }
        recovery.failed(retryable)
    }

    // A lost transport never reaches this: applyEvent hands it to recovery first.
    private fun closeFailureMessage(reason: CloseReason): String =
        if (reason == CloseReason.REMOTE_EXIT) "The tmux session closed while reconnecting."
        else "The replacement terminal closed before it was ready."

    private fun isCurrent(requestedGeneration: Long): Boolean =
        requestedGeneration == generation && !routeClosed

    /** Shows a host-key [state], which waits for the user, if [requestedGeneration] is current. */
    private fun publishHostKeyState(requestedGeneration: Long, state: TerminalUiState) {
        if (!isCurrent(requestedGeneration)) return
        mutableState.value = state
        recovery.failed(retryable = false)
    }

    /** Throws if [snapshot] belongs to another session than the one this tile opened. */
    private fun checkTarget(snapshot: SessionSnapshot) {
        if (snapshot.sessionId != sessionId || snapshot.identity != expectedIdentity) {
            throw TntmuxException.TargetChanged(RetryClass.NEEDS_USER)
        }
    }

    private fun isCurrentConnection(
        requestedGeneration: Long,
        active: TerminalConnection,
    ): Boolean = requestedGeneration == generation && connection === active && !routeClosed
}
