package com.tntmux.core.workspace

import com.tntmux.core.connections.recoversByItself
import com.tntmux.core.model.TerminalGrid
import com.tntmux.ffi.BusyReason
import com.tntmux.ffi.PaneSnapshot
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.SessionSnapshot
import com.tntmux.ffi.TntmuxException
import com.tntmux.ffi.WindowGrid
import com.tntmux.ffi.WindowSnapshot
import java.util.IdentityHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val RESIZE_DEBOUNCE_MS = 250L
private const val PIN_RETRY_MS = 250L
private const val PIN_WAIT_MS = 10_000L

fun TerminalGrid.toCore() = WindowGrid(columns.toUShort(), rows.toUShort())

fun WindowSnapshot.grid(): TerminalGrid =
    TerminalGrid(
        width.toInt().takeIf { it >= 2 } ?: panes.maxOf { it.x.toInt() + it.width.toInt() },
        height.toInt().takeIf { it >= 2 } ?: panes.maxOf { it.y.toInt() + it.height.toInt() },
    )

data class TerminalPane(val snapshot: PaneSnapshot, val engine: TerminalEngine)

data class TerminalWindowFrame(
    val id: ULong,
    val grid: TerminalGrid,
    val panes: List<TerminalPane>,
    val layoutToken: String = "",
    val dividers: List<com.tntmux.ffi.PaneDivider> = emptyList(),
)

data class GridUpdateState(val pending: Boolean = false, val error: String? = null)

enum class PaneEditMode {
    NONE,
    RESIZE,
    REARRANGE,
}

/** Fit uniform glyphs using the renderer's fractional geometry, without a clipping floor. */
fun fitGridFont(
    grid: TerminalGrid,
    width: Int,
    height: Int,
    measure: (Float) -> Pair<Float, Float>,
): Float {
    var low = 0.01f
    var high = 1024f
    repeat(20) {
        val mid = (low + high) / 2
        val (cellWidth, cellHeight) = measure(mid)
        if (cellWidth * grid.columns <= width && cellHeight * grid.rows <= height) low = mid
        else high = mid
    }
    return low
}

/**
 * A tile's window size: the grid the tile asks tmux for, starting from its saved [grid], the lease
 * that holds its window at that grid, or at a presentation's grid while one is set, while the tile
 * shows, and the worker that sends each resize once the requests settle. The worker runs in
 * [tasks], and [tile] says what sizing needs of the tile.
 */
internal class WindowSizing(
    grid: TerminalGrid?,
    private val tasks: CoroutineScope,
    private val tile: Tile,
) {
    /** What sizing reads of its tile, and asks of it, as the tile's controller knows it. */
    interface Tile {
        /** Whether the tile is Live. */
        val live: Boolean

        /** Whether the tile has a snapshot installed. */
        val snapshotInstalled: Boolean

        /** Whether the tile is in a pane edit mode, or a pane edit is pending. */
        val editingPanes: Boolean

        /** Whether a window switch is pending. */
        val switchingWindow: Boolean

        /** The generation of the tile's connection. */
        val generation: Long

        /** The connection of the current generation. */
        val connection: TerminalConnection?

        /** Whether the tile's route is closed, which ends its sizing. */
        val routeClosed: Boolean

        /** Whether the tile wants output, as it does while it shows. */
        val outputWanted: Boolean

        /** Whether the app's desktop presentation is currently in the foreground. */
        val presentationForeground: Boolean

        /** The tmux window id this tile is bound to, if known. */
        val boundWindowId: ULong?

        /** Whether the tile's sizing policy permits acquiring a new pin during a grid edit. */
        val canAcquirePin: Boolean

        /** The grid of the window that the tile's frame shows. */
        val frameGrid: TerminalGrid?

        /** How many snapshots the tile has installed. */
        val snapshotInstalls: Long

        /** Saves [grid] as the grid that the tile asks tmux for. */
        suspend fun commitGrid(grid: TerminalGrid)

        /** Whether [connection], of [generation], is still the tile's, on an open route. */
        fun isCurrentConnection(generation: Long, connection: TerminalConnection): Boolean

        /**
         * Reseeds the tile in [generation] for a resize, if [needed] says so under its event lock.
         */
        suspend fun reseed(generation: Long, needed: () -> Boolean)

        /**
         * Fails [connection], of [generation], with [message]. A [retryable] failure recovers by
         * itself, and one with [gone] lost its target.
         */
        fun fail(
            generation: Long,
            connection: TerminalConnection,
            message: String,
            retryable: Boolean,
            gone: TargetLoss?,
        )
    }

    /**
     * A pin's grids: the tile's saved [grid], and the [pinned] grid it sent, which is the
     * presentation's grid while one is set and the saved grid otherwise.
     */
    class Pin(val grid: TerminalGrid, val pinned: TerminalGrid)

    private var gridIntent: TerminalGrid? = grid
    private var pendingSavedGrid: TerminalGrid? = null
    private val leases = IdentityHashMap<TerminalConnection, ULong>()
    private val claims = IdentityHashMap<TerminalConnection, ULong>()
    private val leasedWindow: ULong?
        get() = tile.connection?.let(leases::get)

    private var requestedDimensions: Pair<UShort, UShort>? = null
    private var sentDimensions: Pair<UShort, UShort>? = null
    private var resizeVersion = 0L
    private var resizeJob: Job? = null
    // The tile's window requests (its pin, resizes, pane edits, and the release while hidden), one
    // at a time: the core refuses one while another is pending. Never held while waiting for the
    // tile's event lock; a stuck request holds it until the core's own timeout.
    private val windowRequest = Mutex()
    private val mutableGridUpdate = MutableStateFlow(GridUpdateState())
    private val mutablePinned = MutableStateFlow(false)

    /** Whether the tile's grid waits to be sent, and why its last send failed. */
    val gridUpdate: StateFlow<GridUpdateState> = mutableGridUpdate

    /** Whether the tile's active connection currently holds tmux's `window-size` pin. */
    val pinned: StateFlow<Boolean> = mutablePinned

    /** A temporary fullscreen grid: sent to tmux in place of the saved grid, never saved. */
    private var presentation: TerminalGrid? = null
    private var unconfirmedPin: Pin? = null

    /** Whether the tile's connection holds its window's size: from the pin until the release. */
    val leased: Boolean
        get() = leasedWindow != null

    private fun syncPinned() {
        mutablePinned.value = leasedWindow != null
    }

    /**
     * Asks for one text size [bigger] or smaller, from the grid still to be sent, else the one
     * shown ([TerminalController.stepText]). Returns true when a resize was scheduled.
     */
    fun stepText(bigger: Boolean): Boolean {
        // (A closed route has no snapshot installed, so the request below is never refused.)
        if (
            !tile.live ||
                !tile.snapshotInstalled ||
                tile.editingPanes ||
                tile.switchingWindow ||
                presentation != null
        )
            return false
        val pending = gridUpdate.value.pending
        val basis =
            requestedDimensions
                ?.takeIf { pending }
                ?.let { (columns, rows) -> TerminalGrid(columns.toInt(), rows.toInt()) }
                ?: tile.frameGrid!!
        val grid = basis.stepped(bigger) ?: return false
        // From what shows, the step may land on the grid last asked for, which another client's
        // resize replaced: ask again.
        if (!pending) requestedDimensions = null
        requestGrid(grid)
        return true
    }

    /** Asks tmux for [grid], clamped, while the tile is Live and edits no panes or windows. */
    fun requestGrid(grid: TerminalGrid) {
        if (tile.editingPanes || tile.switchingWindow) return
        // The app closes a route only in TerminalController.close(), which publishes Closed before
        // it returns.
        if (!tile.live) return
        val dimensions =
            grid.columns.coerceIn(2, 512).toUShort() to grid.rows.coerceIn(2, 256).toUShort()
        if (requestedDimensions == dimensions && gridUpdate.value.error == null) return
        requestedDimensions = dimensions
        scheduleGrid()
    }

    /**
     * Sends [grid], clamped, in place of the saved grid, or the saved grid again for null
     * ([TerminalController.presentGrid]).
     */
    fun presentGrid(grid: TerminalGrid?) {
        val clamped = grid?.let {
            TerminalGrid(it.columns.coerceIn(2, 512), it.rows.coerceIn(2, 256))
        }
        if (clamped == presentation) return
        presentation = clamped
        if (fitAllowed()) scheduleGrid()
    }

    // Pane edits address the current layout, so a fullscreen fit waits until they end.
    private fun fitAllowed() = tile.live && !tile.editingPanes

    /**
     * Sends a fit (or its release) deferred while not Live or editing panes; a failed send still
     * waits for Retry.
     */
    fun sendDeferredFit() {
        if (
            fitAllowed() &&
                resizeJob == null &&
                gridUpdate.value.error == null &&
                targetDimensions() != sentDimensions
        )
            scheduleGrid()
    }

    private fun scheduleGrid() {
        mutableGridUpdate.value = GridUpdateState(pending = true)
        resizeVersion++
        ensureResizeWorker()
    }

    /** What tmux should show: the presentation, else the saved grid intent. */
    private fun targetDimensions(): Pair<UShort, UShort>? =
        presentation?.let { it.columns.toUShort() to it.rows.toUShort() } ?: requestedDimensions

    /**
     * Takes [grid], which the collection has durably committed, as the saved grid, and asks for it
     * now if the tile is Live, else once it is.
     */
    fun applySavedGridIntent(grid: TerminalGrid) {
        if (tile.routeClosed) return
        gridIntent = grid
        pendingSavedGrid = grid
        if (tile.live) {
            pendingSavedGrid = null
            requestGrid(grid)
        }
    }

    /** Asks for the requested or presented grid again after a sizing error. */
    fun retryGrid() {
        if (!tile.live || tile.switchingWindow) return
        if (targetDimensions() == null) return
        sentDimensions = null
        scheduleGrid()
    }

    /**
     * Sends what waited for the tile to go Live: a saved grid that the collection committed
     * meanwhile, then a deferred fit.
     */
    fun sendPending() {
        pendingSavedGrid?.let { desired ->
            pendingSavedGrid = null
            requestGrid(desired)
        }
        sendDeferredFit()
    }

    /** Forgets the grids asked for and sent, as the connection fails: the next pin sets both. */
    fun forgetDimensions() {
        requestedDimensions = null
        sentDimensions = null
        unconfirmedPin = null
    }

    /** Whether [active] already holds a passive edit claim. */
    fun isClaimed(active: TerminalConnection): Boolean = claims.containsKey(active)

    /**
     * Establishes passive edit ownership of [windowId] on [active] without resizing tmux,
     * serialized with [windowRequest] and waiting out a pending release just like [pin].
     */
    suspend fun claimWindow(generation: Long, active: TerminalConnection, windowId: ULong) {
        windowRequest.withLock {
            if (claims.containsKey(active)) return
            retryWhileSizingPending { active.claimWindow(windowId) }
            if (tile.isCurrentConnection(generation, active)) claims[active] = windowId
        }
    }

    /**
     * Pins [windowId] before revealing output or transitioning from passive to pinned when the tile
     * already has a committed [gridIntent], avoiding a live `SIGWINCH` and a redundant pre-pin
     * capture. Returns tmux's confirmed [WindowGrid], or null when [gridIntent] is not yet known or
     * [active] is no longer current.
     */
    suspend fun pinKnownWindow(
        generation: Long,
        active: TerminalConnection,
        windowId: ULong,
    ): WindowGrid? {
        val grid = gridIntent ?: return null
        val pinned = presentation ?: grid
        var confirmed: WindowGrid? = null
        windowRequest.withLock {
            claims.remove(active)
            leases[active] = windowId
            syncPinned()
            val actual = pin(active, windowId, pinned.toCore())
            if (tile.isCurrentConnection(generation, active)) {
                unconfirmedPin = Pin(grid, pinned)
                confirmed = actual
            }
        }
        return confirmed
    }

    /**
     * Saves the tile's grid, which is the saved grid or else [window]'s own, then pins [window]
     * through [active], of [generation], at that grid; a presentation is pinned in its place. The
     * lease it takes lasts even if the pin fails, so cleanup gives the size back. Returns the pin's
     * grids for [confirmPendingPin], or null once [active] is no longer current.
     */
    suspend fun pinWindow(
        generation: Long,
        active: TerminalConnection,
        window: WindowSnapshot,
    ): Pin? {
        // A handle save may have completed while binding waited on the collection mutex.
        val grid = gridIntent ?: window.grid()
        // Persist before any remote side effect, including the first manual pin.
        tile.commitGrid(grid)
        currentCoroutineContext().ensureActive()
        if (!tile.isCurrentConnection(generation, active)) return null
        gridIntent = grid
        // A fullscreen presentation is pinned in place of the saved grid, which stays the intent.
        val pinned = presentation ?: grid
        var result: Pin? = null
        windowRequest.withLock {
            claims.remove(active)
            leases[active] = window.id // cleanup owns even an uncertain failed command
            syncPinned()
            pin(active, window.id, pinned.toCore())
            if (tile.isCurrentConnection(generation, active)) {
                result = Pin(grid, pinned)
                unconfirmedPin = result
            }
        }
        return result
    }

    /**
     * Confirms the pending pin without rebuilding the live emulator when [currentGrid] and tmux's
     * confirmed [actual] grid already match the pinned target.
     */
    fun confirmLivePin(currentGrid: TerminalGrid?, actual: WindowGrid): Boolean {
        val pin = unconfirmedPin ?: return false
        if (currentGrid != pin.pinned || actual != pin.pinned.toCore()) return false
        unconfirmedPin = null
        sentDimensions = pin.pinned.columns.toUShort() to pin.pinned.rows.toUShort()
        if (resizeJob == null) {
            requestedDimensions = pin.grid.columns.toUShort() to pin.grid.rows.toUShort()
            mutableGridUpdate.value = GridUpdateState()
            sendDeferredFit()
        }
        return true
    }

    /**
     * Checks that the leased window shows the pending pin's grid in [snapshot], captured after the
     * pin, and records the pin as sent. Returns that window, or null when no pin awaits
     * confirmation.
     */
    fun confirmPendingPin(snapshot: SessionSnapshot): WindowSnapshot? {
        val pin = unconfirmedPin ?: return null
        unconfirmedPin = null
        val window =
            snapshot.windows.firstOrNull { it.id == leasedWindow }
                ?: throw TntmuxException.WindowGone(RetryClass.NEEDS_USER)
        check(window.grid() == pin.pinned) { "Window grid was not confirmed" }
        sentDimensions = pin.pinned.columns.toUShort() to pin.pinned.rows.toUShort()
        requestedDimensions = pin.grid.columns.toUShort() to pin.grid.rows.toUShort()
        mutableGridUpdate.value = GridUpdateState()
        return window
    }

    /**
     * Gives [active]'s window size back to tmux (`window-size latest`) while the tile is hidden.
     * Best effort, as on detach: the pin when the tile shows takes the window either way.
     */
    suspend fun releaseHiddenSize(active: TerminalConnection) {
        windowRequest.withLock {
            val window = leases.remove(active) ?: return
            unconfirmedPin = null
            syncPinned()
            runCatching { active.sizeWindow(window, null, false) }
                .onFailure { error ->
                    currentCoroutineContext().ensureActive()
                    logReleaseFailure(error)
                }
        }
    }

    /**
     * [active]'s pin of [window] at [grid]. A release the core didn't confirm within its two
     * seconds (best effort, above) stays pending there until tmux answers it, and the core refuses
     * a pin meanwhile: the pin waits for that answer, ten seconds at most, while the tile still
     * shows.
     */
    private suspend fun pin(
        active: TerminalConnection,
        window: ULong,
        grid: WindowGrid,
    ): WindowGrid = retryWhileSizingPending { active.sizeWindow(window, grid, true) }

    private suspend fun <T> retryWhileSizingPending(block: suspend () -> T): T {
        var waited = 0L
        while (true) {
            try {
                return block()
            } catch (error: TntmuxException.Busy) {
                if (
                    error.reason != BusyReason.SIZING_PENDING ||
                        waited >= PIN_WAIT_MS ||
                        !tile.outputWanted
                )
                    throw error
            }
            delay(PIN_RETRY_MS)
            waited += PIN_RETRY_MS
        }
    }

    /**
     * Gives the leased window's size back to tmux through [active], or releases a passive claim, as
     * the tile switches windows. The lease lasts until [endLease].
     */
    suspend fun unpin(active: TerminalConnection) {
        windowRequest.withLock {
            val target = leases[active] ?: claims.remove(active)
            target?.let { active.sizeWindow(it, null, false) }
        }
    }

    /**
     * Ends [owned]'s lease and any passive claim, and returns the pinned window it held, if any.
     */
    fun endLease(owned: TerminalConnection): ULong? {
        unconfirmedPin = null
        claims.remove(owned)
        val removed = leases.remove(owned)
        syncPinned()
        return removed
    }

    /** Gives [window]'s size back to tmux through [owned] as it detaches, best effort. */
    suspend fun release(owned: TerminalConnection, window: ULong) {
        runCatching { owned.sizeWindow(window, null, false) }.onFailure(::logReleaseFailure)
    }

    /** Runs [block] as one of the tile's window requests, which run one at a time. */
    suspend fun <T> withWindowRequest(block: suspend () -> T): T = windowRequest.withLock {
        block()
    }

    /** Stops the resize worker, if one runs, and clears pending grid-update state. */
    fun cancelResizeWork() {
        val owned = resizeJob
        resizeJob = null
        owned?.cancel()
        if (mutableGridUpdate.value.pending) mutableGridUpdate.value = GridUpdateState()
    }

    private fun ensureResizeWorker() {
        if (resizeJob != null) return
        val requestedGeneration = tile.generation
        lateinit var worker: Job
        worker =
            tasks.launch(start = CoroutineStart.LAZY) {
                try {
                    var observedVersion = resizeVersion
                    while (true) {
                        delay(RESIZE_DEBOUNCE_MS)
                        if (requestedGeneration != tile.generation || tile.routeClosed) {
                            return@launch
                        }
                        // A same-generation layout refresh temporarily withdraws
                        // Live. Keep the durable edit queued until reconciliation
                        // finishes rather than stranding an unchanged request.
                        if (!tile.snapshotInstalled) continue
                        if (observedVersion == resizeVersion) break
                        observedVersion = resizeVersion
                    }

                    // Do not cancel an in-flight UniFFI size request: its synchronous
                    // native side effect cannot be interrupted. If dimensions
                    // change while it runs, send the newest value immediately
                    // after it returns so a stale call can never win last.
                    while (true) {
                        val presented = presentation
                        val dimensions = targetDimensions() ?: return@launch
                        val grid = TerminalGrid(dimensions.first.toInt(), dimensions.second.toInt())
                        val active = tile.connection ?: return@launch
                        // A presentation is never saved; the saved grid's commit is a no-op when
                        // unchanged.
                        if (presented == null) {
                            tile.commitGrid(grid)
                            if (!tile.isCurrentConnection(requestedGeneration, active))
                                return@launch
                            gridIntent = grid
                        }
                        if (tile.frameGrid == grid) {
                            sentDimensions = dimensions
                            mutableGridUpdate.value = GridUpdateState()
                            return@launch
                        }
                        // Hidden, its size given back: the pin when it shows sends this intent
                        // (pinWindow). A visible foreground tile that was passively following
                        // acquires a pin only for an active presentation or when sizing policy
                        // permits pinning (never on fullscreen exit when passive).
                        val installsBefore =
                            windowRequest.withLock {
                                val existing = leasedWindow
                                val target =
                                    existing
                                        ?: tile.boundWindowId?.takeIf {
                                            tile.outputWanted &&
                                                tile.presentationForeground &&
                                                (presented != null || tile.canAcquirePin)
                                        }
                                        ?: return@withLock null
                                val acquiring = existing == null
                                if (acquiring) {
                                    claims.remove(active)
                                    leases[active] = target
                                    syncPinned()
                                }
                                tile.snapshotInstalls.also {
                                    active.sizeWindow(target, grid.toCore(), acquiring)
                                    unconfirmedPin = null
                                }
                            }
                                ?: run {
                                    sentDimensions = dimensions
                                    mutableGridUpdate.value = GridUpdateState()
                                    return@launch
                                }
                        if (!tile.isCurrentConnection(requestedGeneration, active)) return@launch
                        // tmux's layout change usually reseeds the window first: one reseed per
                        // resize.
                        tile.reseed(requestedGeneration) {
                            tile.snapshotInstalls == installsBefore || tile.frameGrid != grid
                        }
                        mutableGridUpdate.value =
                            GridUpdateState(pending = targetDimensions() != dimensions)
                        if (!tile.isCurrentConnection(requestedGeneration, active)) return@launch
                        sentDimensions = dimensions
                        if (targetDimensions() == dimensions) return@launch
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    mutableGridUpdate.value =
                        GridUpdateState(
                            pending = true,
                            error =
                                if (error is TntmuxException) tmuxEditFailure(error)
                                else error.message ?: "Sizing failed. Retry.",
                        )
                    val loss = targetLoss(error)
                    val retryable =
                        error is TntmuxException.RetryableTransport && recoversByItself(error)
                    if (loss != null || retryable)
                        tile.connection?.let { active ->
                            tile.fail(
                                requestedGeneration,
                                active,
                                loss?.let(::goneMessage) ?: "Connection lost while sizing.",
                                retryable,
                                loss,
                            )
                        }
                } finally {
                    if (resizeJob === worker) {
                        resizeJob = null
                        if (
                            requestedGeneration == tile.generation &&
                                tile.snapshotInstalled &&
                                !tile.routeClosed &&
                                mutableGridUpdate.value.error == null &&
                                targetDimensions() != sentDimensions
                        ) {
                            ensureResizeWorker()
                        }
                    }
                }
            }
        resizeJob = worker
        worker.start()
    }

    private fun logReleaseFailure(error: Throwable) {
        val label = if (error is TntmuxException) error::class.simpleName else error.message
        System.err.println("$RESUME_LOG_TAG: Window sizing release was not confirmed: $label")
    }
}
