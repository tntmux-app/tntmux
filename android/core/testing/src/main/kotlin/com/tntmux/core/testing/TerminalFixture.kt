package com.tntmux.core.testing

import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.MouseScrollState
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.input.TerminalMouseMode
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.workspace.AutoRetry
import com.tntmux.core.workspace.TerminalBaseline
import com.tntmux.core.workspace.TerminalBinding
import com.tntmux.core.workspace.TerminalConnection
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalEngine
import com.tntmux.core.workspace.TerminalEngineFactory
import com.tntmux.core.workspace.TerminalListener
import com.tntmux.core.workspace.TerminalService
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.TileEnergy
import com.tntmux.core.workspace.TileOwner
import com.tntmux.core.workspace.TileTarget
import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.HostPin
import com.tntmux.ffi.PaneSnapshot
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.SessionIdentity
import com.tntmux.ffi.SessionSnapshot
import com.tntmux.ffi.TntmuxException
import com.tntmux.ffi.WindowSnapshot
import com.tntmux.programs.ProgramPlugin
import com.tntmux.programs.Programs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.connectbot.terminal.ModifierManager
import org.connectbot.terminal.TerminalEmulator

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalFixture(private val dispatcher: CoroutineDispatcher = StandardTestDispatcher()) {
    val scope = TestScope(dispatcher)
    val service = FakeTerminalService()
    val engine = FakeTerminalEngine()
    val connection = FakeConnection(snapshot())
    var wallTime = 1_234L
    var monotonicTime = 0L
    val reportedDurations = mutableListOf<Long>()
    var reporterFailure: Exception? = null

    /** The session identity this fixture's controllers check: [snapshot]'s own. */
    val identity = checkNotNull(snapshot().identity)
    /** What this fixture's controllers report to their owner, in order. */
    val recoveryResults = mutableListOf<Boolean?>()

    /** The energy counters that each controller this fixture creates records to. */
    var energy: TileEnergy = NoTileEnergy

    /** Settings › Keyboard › Recognize programs, as each controller's owner reads it. */
    var recognizesPrograms = true

    /** The program plugins that each controller this fixture creates gives its panes. */
    var plugins: List<ProgramPlugin> = Programs.all
    private val presenter = Any()

    init {
        service.connections.add(connection)
    }

    /**
     * A controller whose [FakeTileOwner] runs each recovery attempt it asks for, as the workspace
     * opens one. Its owner never retries after a result, so tests call [recover] for each attempt
     * the coordinator would schedule.
     */
    fun create(initialHost: SavedHost = host()): TerminalController {
        val controller = controller(initialHost)
        controller.start()
        return controller
    }

    /**
     * A [create]d controller that a presenter shows, as the workspace's desktop shows each tile.
     */
    fun createShown(initialHost: SavedHost = host()): TerminalController {
        val controller = controller(initialHost)
        controller.showPresentation(presenter)
        controller.start()
        return controller
    }

    /**
     * Makes each connection's attach show the screen its open captured when binding output and
     * confirming its window's pin, so a screen a test queues reaches only a later fetch. Once the
     * attach binds its output, every call reaches the fake.
     */
    fun attachShowsOpenedScreen() {
        service.onOpen = { _, connection ->
            object : TerminalConnection by connection {
                private var attaching = true
                private var opened: SessionSnapshot? = null

                override suspend fun snapshot(): SessionSnapshot =
                    connection.snapshot().also {
                        if (attaching && opened == null) opened = it
                    }

                override suspend fun setOutputWindow(windowId: ULong?): SessionSnapshot {
                    val bound = connection.setOutputWindow(windowId)
                    val screen = opened ?: return bound
                    attaching = false
                    opened = null
                    return screen
                }
            }
        }
    }

    /** Runs the attempt that the coordinator's worker would run for [controller]. */
    fun recover(controller: TerminalController) {
        scope.launch { controller.recoverAttempt() }
    }

    private fun controller(initialHost: SavedHost): TerminalController {
        val owner = FakeTileOwner(scope, recoveryResults::add) { recognizesPrograms }
        return TerminalController(
                initialHost = initialHost,
                sessionId = 42u,
                target = tileTarget(identity = identity),
                owner = owner,
                energy = energy,
                service = service,
                engineFactory =
                    TerminalEngineFactory { input ->
                        engine.onInput = input
                        engine
                    },
                plugins = plugins,
                suppliedScope = scope,
                terminalDispatcher = dispatcher,
                detachDispatcher = dispatcher,
                wallClockMillis = { wallTime },
                monotonicMillis = { monotonicTime },
                freshLiveReporter = { duration ->
                    reportedDurations += duration
                    reporterFailure?.let { throw it }
                },
            )
            .also { owner.controller = it }
    }

    /**
     * What a controller shows once its live [frame] fails with [message]: the frame, stale since
     * [wallTime], and the owner's [retry], if it retries by itself.
     */
    fun stale(
        message: String,
        retry: AutoRetry? = AutoRetry(),
        frame: TerminalUiState.Live = TerminalUiState.Live("remote", 7u, false),
    ) = TerminalUiState.Reconnecting(frame, wallTime, inFlight = false, message, retry)

    fun runCurrent() = scope.testScheduler.runCurrent()

    fun close(viewModel: TerminalController) {
        viewModel.close()
        // Join consumers and surface uncaught coroutine failures; do not hide
        // them by just canceling this manually driven test scope.
        scope.runTest {}
    }
}

/**
 * Stands in for the workspace as a tile's owner. It runs each recovery attempt that [controller]
 * asks for at once, in [scope], and reports how each ended to [results]. Unlike the workspace's
 * coordinator, it checks no host and retries nothing. Without a [scope], it runs no attempt.
 * [bindings] and [grids] save the tile's choices.
 */
class FakeTileOwner(
    private val scope: CoroutineScope? = null,
    private val results: (Boolean?) -> Unit = {},
    private val bindings: suspend (TerminalBinding) -> Unit = {},
    private val grids: suspend (TerminalGrid) -> Unit = {},
    private val programs: () -> Boolean = { true },
) : TileOwner {
    /** The controller that this owner's tile opens, set once the test creates it. */
    lateinit var controller: TerminalController

    /** How many attempts the controller has asked for. */
    var requests = 0
        private set

    override suspend fun commitBinding(binding: TerminalBinding) = bindings(binding)

    override suspend fun commitGrid(grid: TerminalGrid) = grids(grid)

    override fun recognizesPrograms() = programs()

    override fun requestRecovery() {
        requests += 1
        scope?.launch { controller.recoverAttempt() }
    }

    override fun recoveryEnded(retryable: Boolean?) = results(retryable)

    override fun outputDemandChanged() = Unit
}

/** The fixture's session as a tile's target, showing [windowId] and [paneId], with [grid] saved. */
fun tileTarget(
    windowId: ULong? = null,
    paneId: ULong? = null,
    grid: TerminalGrid? = null,
    identity: SessionIdentity = checkNotNull(snapshot().identity),
) = TileTarget(identity, windowId, paneId, grid)

/**
 * The screen captures an attach takes while its tile wants output, before any fetch a test asks
 * for: one as it opens (`setOutputWindow` confirms the pin directly without a second `snapshot()`).
 */
const val ATTACH_CAPTURES = 1

/** What a controller says once it loses its host's connection: a tailnet host needs Tailscale. */
const val CONNECTION_LOST =
    "The host connection was lost. Tailscale must be on and signed in on this phone."

/** What a controller says when it can't reach its host: a tailnet host needs Tailscale. */
const val UNREACHABLE =
    "The host could not be reached. Tailscale must be on and signed in on this phone."

/** What a controller says once its host's connection settings change under it. */
const val HOST_CHANGED = "Host settings changed. Choose a session again."

/** No held Tailscale logins, for a terminal service that no test signs in through. */
val NoSignIns: StateFlow<Map<com.tntmux.core.workspace.SignInHost, String>> =
    MutableStateFlow(emptyMap())

class FakeTerminalService : TerminalService {
    override val signIns =
        MutableStateFlow<Map<com.tntmux.core.workspace.SignInHost, String>>(emptyMap())
    val listeners = mutableListOf<TerminalListener>()
    val connections = mutableListOf<FakeConnection>()
    val openFailures = ArrayDeque<Exception>()
    val accepted = mutableListOf<HostKeyFirstContact>()
    val requestedHosts = mutableListOf<SavedHost>()
    var openCalls = 0
    var acceptFailure: Exception? = null
    var acceptCalls = 0
    val acceptStarted = CompletableDeferred<Unit>()
    var acceptGate: CompletableDeferred<Unit>? = null
    var onOpen: ((TerminalListener, FakeConnection) -> TerminalConnection)? = null
    val openStarted = CompletableDeferred<Unit>()
    var openGate: CompletableDeferred<Unit>? = null
    var failureAfterOpenGate: Exception? = null
    var suspendCalls = 0
    val operationLog = mutableListOf<String>()
    var suspendGate: CompletableDeferred<Unit>? = null
    var suspendFailure: Exception? = null
    var yieldAfterOpen = false
    private var failedBoundary = false
    val boundaryFailedForTesting: Boolean
        get() = failedBoundary

    override suspend fun openChecked(
        host: SavedHost,
        sessionId: ULong,
        expected: SessionIdentity?,
        listener: TerminalListener,
    ): TerminalConnection {
        openCalls += 1
        requestedHosts += host
        if (failedBoundary) throw TntmuxException.Closed(RetryClass.FATAL)
        listeners += listener
        openGate?.let { gate ->
            openStarted.complete(Unit)
            withContext(NonCancellable) { gate.await() }
            failureAfterOpenGate?.let { throw it }
        }
        if (openFailures.isNotEmpty()) throw openFailures.removeFirst()
        val connection =
            connections.getOrElse(openCalls - 1) {
                FakeConnection(snapshot().copy(sessionId = sessionId)).also(connections::add)
            }
        val opened = onOpen?.invoke(listener, connection) ?: connection
        if (yieldAfterOpen) kotlinx.coroutines.yield()
        return opened
    }

    override suspend fun suspendConnections() {
        suspendCalls += 1
        operationLog += "suspend"
        suspendGate?.let { withContext(NonCancellable) { it.await() } }
        suspendFailure?.let {
            failedBoundary = true
            throw it
        }
        failedBoundary = false
    }

    override suspend fun acceptHostKey(contact: HostKeyFirstContact): Boolean {
        acceptCalls++
        acceptStarted.complete(Unit)
        acceptGate?.let { withContext(NonCancellable) { it.await() } }
        acceptFailure?.let { throw it }
        accepted += contact
        return true
    }

    override suspend fun listHostPins(host: SavedHost): List<HostPin> = emptyList()

    override suspend fun removeHostPin(pin: HostPin) = Unit
}

class FakeConnection(initial: SessionSnapshot) : TerminalConnection {
    var skips = 0
    var skipGate: CompletableDeferred<Unit>? = null
    var skipFailure: Exception? = null

    override suspend fun skipOutput() {
        skips++
        super.skipOutput()
        skipGate?.await()
        skipFailure?.let { throw it }
    }

    val protocolLog = mutableListOf<String>()
    val outputWindows = mutableListOf<ULong?>()
    var outputGate: CompletableDeferred<Unit>? = null
    var outputFailure: Exception? = null

    override suspend fun setOutputWindow(windowId: ULong?): SessionSnapshot {
        outputWindows += windowId
        protocolLog += "output:$windowId"
        outputGate?.let { withContext(NonCancellable) { it.await() } }
        outputFailure?.let { throw it }
        return snapshots.first()
    }

    val swaps = FakePaneSwaps()

    override suspend fun swapPanes(
        windowId: ULong,
        layoutToken: String,
        sourcePaneId: ULong,
        destinationPaneId: ULong,
    ) =
        if (swaps.unsupported)
            super.swapPanes(windowId, layoutToken, sourcePaneId, destinationPaneId)
        else swaps.swap(windowId, layoutToken, sourcePaneId, destinationPaneId)

    override suspend fun splitPane(
        windowId: ULong,
        layoutToken: String,
        paneId: ULong,
        beside: Boolean,
    ) = swaps.split(windowId, layoutToken, paneId, beside)

    override suspend fun zoomPane(windowId: ULong, layoutToken: String, paneId: ULong) =
        swaps.zoom(windowId, layoutToken, paneId)

    override suspend fun edit(edit: com.tntmux.core.workspace.TmuxEdit) = swaps.tmux(edit)

    val dividerRequests = mutableListOf<Triple<ULong, UInt, Int>>()
    val dividerTokens = mutableListOf<String>()
    var dividerGate: CompletableDeferred<Unit>? = null
    var dividerFailure: Exception? = null
    var dividerUnsupported = false
    var onDividerResize: (() -> Unit)? = null

    override suspend fun resizeDivider(
        windowId: ULong,
        layoutToken: String,
        dividerId: UInt,
        cells: Int,
    ) {
        if (dividerUnsupported) return super.resizeDivider(windowId, layoutToken, dividerId, cells)
        dividerRequests += Triple(windowId, dividerId, cells)
        dividerTokens += layoutToken
        dividerGate?.let { withContext(NonCancellable) { it.await() } }
        dividerFailure?.let { throw it }
        onDividerResize?.invoke()
    }

    val claimedWindows = mutableListOf<ULong>()
    var claimFailure: Exception? = null
    val windowSizes = mutableListOf<Triple<ULong, com.tntmux.ffi.WindowGrid?, Boolean>>()
    var sizeFailure: Exception? = null
    var sizeGate: CompletableDeferred<Unit>? = null
    var onWindowSize: (() -> Unit)? = null
    val sizeStarted = CompletableDeferred<Unit>()

    override suspend fun claimWindow(windowId: ULong) {
        claimedWindows += windowId
        protocolLog += "claim:$windowId"
        claimFailure?.let { throw it }
    }

    /**
     * Updates [snapshots] immediately when [grid] changes, which causes the next resnapshot after
     * `WindowSizing`'s 250 ms debounce to reseed the fake screen and move cursors.
     */
    override suspend fun sizeWindow(
        windowId: ULong,
        grid: com.tntmux.ffi.WindowGrid?,
        acquire: Boolean,
    ): com.tntmux.ffi.WindowGrid {
        windowSizes += Triple(windowId, grid, acquire)
        protocolLog += "size:$windowId:${grid != null}"
        sizeStarted.complete(Unit)
        sizeGate?.let { withContext(NonCancellable) { it.await() } }
        sizeFailure?.let { throw it }
        val window = snapshots.first().windows.first { it.id == windowId }
        val current =
            com.tntmux.ffi.WindowGrid(
                window.width.takeIf { it >= 2u }
                    ?: window.panes.maxOf { (it.x + it.width).toUShort() },
                window.height.takeIf { it >= 2u }
                    ?: window.panes.maxOf { (it.y + it.height).toUShort() },
            )
        val actual = grid ?: current
        if (grid != null && grid != current) {
            val updated =
                snapshots
                    .last()
                    .copy(
                        windows =
                            snapshots.last().windows.map { old ->
                                if (old.id != windowId) old
                                else
                                    old.copy(
                                        width = grid.columns,
                                        height = grid.rows,
                                        panes =
                                            old.panes.map { pane ->
                                                fun scaled(
                                                    value: UShort,
                                                    from: UShort,
                                                    to: UShort,
                                                ) =
                                                    (value.toInt() * to.toInt() / from.toInt())
                                                        .toUShort()
                                                pane.copy(
                                                    x =
                                                        scaled(
                                                            pane.x,
                                                            current.columns,
                                                            grid.columns,
                                                        ),
                                                    y = scaled(pane.y, current.rows, grid.rows),
                                                    width =
                                                        scaled(
                                                                pane.width,
                                                                current.columns,
                                                                grid.columns,
                                                            )
                                                            .coerceAtLeast(1u),
                                                    height =
                                                        scaled(pane.height, current.rows, grid.rows)
                                                            .coerceAtLeast(1u),
                                                )
                                            },
                                    )
                            },
                    )
            snapshots.clear()
            snapshots.add(updated)
        }
        onWindowSize?.invoke()
        return actual
    }

    val snapshots = ArrayDeque<SessionSnapshot>().apply { add(initial) }
    val inputs = mutableListOf<Pair<ULong, ByteArray>>()
    /** Each key send's quiet gap before Enter, in order. */
    val enterGaps = mutableListOf<UInt>()
    val pastes = mutableListOf<FakePaste>()
    val outbound = mutableListOf<FakeOutbound>()
    val flowControl = mutableListOf<UInt>()
    val continues = mutableListOf<ULong>()
    val pausedRefreshes = mutableListOf<ULong>()
    val modeExits = mutableListOf<ULong>()
    var snapshotCalls = 0
    var detaches = 0
    var calledFromCallback = false
    val sendStarted = CompletableDeferred<Unit>()
    val continueStarted = CompletableDeferred<Unit>()
    val exitModeStarted = CompletableDeferred<Unit>()
    val snapshotStarted = CompletableDeferred<Unit>()
    val flowControlStarted = CompletableDeferred<Unit>()
    var flowControlGate: CompletableDeferred<Unit>? = null
    var sendGate: CompletableDeferred<Unit>? = null
    var continueGate: CompletableDeferred<Unit>? = null
    var refreshPausedGate: CompletableDeferred<Unit>? = null
    var exitModeGate: CompletableDeferred<Unit>? = null
    var snapshotGate: CompletableDeferred<Unit>? = null
    val snapshotGates = ArrayDeque<CompletableDeferred<Unit>>()
    var sendFailure: Exception? = null
    var pasteFailure: Exception? = null
    var continueFailure: Exception? = null
    var refreshPausedFailure: Exception? = null
    var exitModeFailure: Exception? = null
    var snapshotFailure: Exception? = null
    var onRefreshPausedPane: ((ULong) -> SessionSnapshot)? = null

    override suspend fun refreshPausedPane(paneId: ULong): SessionSnapshot {
        pausedRefreshes += paneId
        protocolLog += "refresh-paused:$paneId"
        refreshPausedGate?.let { withContext(NonCancellable) { it.await() } }
        refreshPausedFailure?.let { throw it }
        return onRefreshPausedPane?.invoke(paneId)
            ?: if (snapshots.size > 1) snapshots.removeFirst() else snapshots.first()
    }

    override suspend fun snapshot(): SessionSnapshot {
        snapshotCalls += 1
        (snapshotGates.removeFirstOrNull() ?: snapshotGate)?.let { gate ->
            snapshotStarted.complete(Unit)
            withContext(NonCancellable) { gate.await() }
        }
        snapshotFailure?.let { throw it }
        return if (snapshots.size > 1) snapshots.removeFirst() else snapshots.first()
    }

    override suspend fun sendBytes(paneId: ULong, bytes: ByteArray, enterGapMillis: UInt) {
        enterGaps += enterGapMillis
        sendGate?.let { gate ->
            sendStarted.complete(Unit)
            withContext(NonCancellable) { gate.await() }
        }
        sendFailure?.let { throw it }
        val copied = bytes.copyOf()
        inputs += paneId to copied
        outbound += FakeOutbound.Keys(paneId, copied)
    }

    override suspend fun sendPaste(
        paneId: ULong,
        bytes: ByteArray,
        bracketed: Boolean,
    ) {
        sendGate?.let { gate ->
            sendStarted.complete(Unit)
            withContext(NonCancellable) { gate.await() }
        }
        pasteFailure?.let { throw it }
        val paste = FakePaste(paneId, bytes.copyOf(), bracketed)
        pastes += paste
        outbound += FakeOutbound.Paste(paste)
    }

    override suspend fun enableFlowControl(pauseAfterSeconds: UInt) {
        flowControlStarted.complete(Unit)
        flowControlGate?.let { withContext(NonCancellable) { it.await() } }
        flowControl += pauseAfterSeconds
    }

    override suspend fun continuePane(paneId: ULong) {
        continueGate?.let { gate ->
            continueStarted.complete(Unit)
            withContext(NonCancellable) { gate.await() }
        }
        continueFailure?.let { throw it }
        continues += paneId
    }

    override suspend fun exitPaneMode(paneId: ULong) {
        exitModeGate?.let { gate ->
            exitModeStarted.complete(Unit)
            withContext(NonCancellable) { gate.await() }
        }
        exitModeFailure?.let { throw it }
        modeExits += paneId
    }

    override fun detach() {
        detaches += 1
    }
}

class FakeTerminalEngine : TerminalEngine {
    override val mouseScrollState
        get() = MouseScrollState(TerminalMouseMode(), 0, activeWriteGeneration)

    override fun dispatchMouseInput(
        resource: TerminalEmulator,
        state: MouseScrollState,
        bytes: ByteArray,
        send: (ByteArray) -> Boolean,
    ): Boolean = false

    override val emulator: StateFlow<TerminalEmulator?> = MutableStateFlow(null)
    override val remoteCopies =
        kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1)
    override val modifierManager: ModifierManager? = null
    private val modifiers = com.tntmux.core.workspace.LatchingModifierManager()
    override val modifierLatch = modifiers.latch
    val modifierToggles = mutableListOf<Pair<TerminalModifier, Boolean>>()
    override var useBracketedPaste: Boolean = true
    val replaced = mutableListOf<PaneSnapshot>()
    val discarded = mutableListOf<PaneSnapshot>()
    val writes = mutableListOf<ByteArray>()
    val dispatched = mutableListOf<ExtraKey>()
    val prepareGates = ArrayDeque<CompletableDeferred<Unit>>()
    val prepareStarted = CompletableDeferred<Unit>()
    val writeGates = ArrayDeque<CompletableDeferred<Unit>>()
    val writeStarted = CompletableDeferred<Unit>()
    private var activeWriteGeneration = Long.MIN_VALUE
    var clearCalls = 0
    var closeCalls = 0
    var prepareFailure: Exception? = null
    var publishFailure: Exception? = null
    var onPublish: (() -> Unit)? = null
    var onClear: (() -> Unit)? = null
    var publishResult = true
    lateinit var onInput: (ByteArray) -> Unit

    override suspend fun prepare(pane: PaneSnapshot): TerminalBaseline {
        prepareGates.removeFirstOrNull()?.let { gate ->
            prepareStarted.complete(Unit)
            withContext(NonCancellable) { gate.await() }
        }
        prepareFailure?.let { throw it }
        return FakeTerminalBaseline(pane)
    }

    override fun publish(baseline: TerminalBaseline): Boolean {
        publishFailure?.let { throw it }
        if (!publishResult) return false
        replaced += (baseline as FakeTerminalBaseline).pane
        onPublish?.invoke()
        return true
    }

    override fun discard(baseline: TerminalBaseline) {
        discarded += (baseline as FakeTerminalBaseline).pane
    }

    override fun clear() {
        clearCalls += 1
        onClear?.invoke()
    }

    override fun onEmulatorPresented(emulator: TerminalEmulator) = Unit

    override fun onEmulatorDismissed(emulator: TerminalEmulator) = Unit

    override fun close() {
        closeCalls++
    }

    override fun activateWriteGeneration(generation: Long) {
        activeWriteGeneration = generation
    }

    val outputLimits = mutableListOf<Int?>()

    override fun setOutputLimit(fps: Int?) {
        outputLimits += fps
    }

    override suspend fun writeIfGeneration(
        generation: Long,
        bytes: ByteArray,
    ) {
        writeGates.removeFirstOrNull()?.let { gate ->
            writeStarted.complete(Unit)
            gate.await()
        }
        if (generation == activeWriteGeneration) {
            writes += bytes.copyOf()
        }
    }

    override fun toggleModifier(modifier: TerminalModifier, lock: Boolean) {
        modifierToggles += modifier to lock
        modifiers.toggle(modifier, lock)
    }

    override fun clearModifiers() = modifiers.clear()

    override fun dispatch(key: ExtraKey) {
        dispatched += key
    }

    fun keyboard(bytes: ByteArray) = onInput(bytes)
}

data class FakePaste(
    val paneId: ULong,
    val bytes: ByteArray,
    val bracketed: Boolean,
)

sealed interface FakeOutbound {
    data class Keys(
        val paneId: ULong,
        val bytes: ByteArray,
    ) : FakeOutbound

    data class Paste(val value: FakePaste) : FakeOutbound
}

data class FakeTerminalBaseline(
    val pane: PaneSnapshot,
) : TerminalBaseline

fun snapshot(
    watermark: ULong = 5u,
    seed: String = "seed",
    paused: Boolean = false,
): SessionSnapshot =
    SessionSnapshot(
        watermark = watermark,
        sessionId = 42u,
        sessionName = "remote",
        windows =
            listOf(
                WindowSnapshot(
                    id = 2u,
                    name = "shell",
                    active = true,
                    panes =
                        listOf(
                            PaneSnapshot(
                                id = 7u,
                                x = 0u,
                                y = 0u,
                                width = 80u,
                                height = 24u,
                                paused = paused,
                                seedRows = listOf(seed.encodeToByteArray()),
                                deltas = byteArrayOf(),
                            ),
                        ),
                ),
            ),
        // The session TerminalFixture's controllers check, which isn't the saved tiles' [identity].
        identity = SessionIdentity(1u, 2u, 3u),
    )
