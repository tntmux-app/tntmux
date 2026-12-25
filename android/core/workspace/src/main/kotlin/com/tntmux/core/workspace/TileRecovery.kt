package com.tntmux.core.workspace

private sealed interface TerminalResumeState {
    data object Foreground : TerminalResumeState

    data class Reconnecting(val stale: StaleTerminal, val startedAtMillis: Long) :
        TerminalResumeState

    data object Closed : TerminalResumeState
}

/**
 * A tile's recovery: the attempts that it asks its [owner] for, and how each ends; the target that
 * an edit of its host's connection settings invalidates; and the stale frame that a lost live tile
 * shows while it reconnects, with how long the reconnect takes to go live, which
 * [freshLiveReporter] reports. [wallClockMillis] dates a stale frame, [monotonicMillis] times a
 * reconnect, and [tile] says what recovery needs of the tile.
 */
internal class TileRecovery(
    private val owner: TileOwner,
    private val wallClockMillis: () -> Long,
    private val monotonicMillis: () -> Long,
    private val freshLiveReporter: (Long) -> Unit,
    private val tile: Tile,
) {
    /** What recovery reads of its tile, and asks of it, as the tile's controller knows it. */
    interface Tile {
        /** Whether the tile is closed for good. */
        val disposed: Boolean

        /** Whether the tile has started. */
        val started: Boolean

        /** Whether the tile's route is closed. */
        val routeClosed: Boolean

        /** Whether the tile holds a connection. */
        val connected: Boolean

        /** What the tile shows. */
        var state: TerminalUiState

        /**
         * Attaches the tile, failing at once with [preflightFailure] when there is one, and waits
         * for the attach to end.
         */
        suspend fun attach(preflightFailure: Throwable?)
    }

    private var targetInvalidated = false
    private var resumeState: TerminalResumeState = TerminalResumeState.Foreground

    /** The frame that a reconnect shows until the tile is live and shown; none outside one. */
    val stale: StaleTerminal?
        get() = (resumeState as? TerminalResumeState.Reconnecting)?.stale

    /** Asks the owner for an attempt, unless the tile's target is invalid. */
    fun request() {
        if (targetInvalidated) return
        owner.requestRecovery()
    }

    /**
     * Invalidates the tile's target, as an edit of its host's connection settings does: the tile
     * asks for no more attempts, and one that it asked for ends waiting for the user.
     */
    fun invalidateTarget() {
        targetInvalidated = true
    }

    /**
     * Runs the owner's attempt, which started at [startedAtMillis]. It attaches the tile, failing
     * at once with [preflightFailure] when there is one. It does nothing for a tile that's
     * disposed, closed, or not started, ends one whose target is invalid as waiting for the user,
     * and reports a tile that's already connected as Live.
     */
    suspend fun attempt(preflightFailure: Throwable?, startedAtMillis: Long) {
        if (tile.disposed || tile.routeClosed || !tile.started) return
        if (targetInvalidated) {
            owner.recoveryEnded(false)
            return
        }
        // A controller with a connection needs no attempt, whatever brought it: a Retry the
        // workspace handles after the tile went live brings one, and a second attach would open a
        // second lease.
        if (tile.connected) {
            live()
            return
        }
        (resumeState as? TerminalResumeState.Reconnecting)?.let {
            resumeState = it.copy(startedAtMillis = startedAtMillis)
        }
        tile.attach(preflightFailure)
    }

    /**
     * The workspace's automatic retry for this tile, shown under the cause of its failure: waiting
     * for its next attempt or a network, or attempting now. A tile in any other state (Live, a
     * prompt) is left as it is; one still attaching says it has no network while there is none. A
     * closed one the user retried attaches, as at a cold start, so its attempt shows at once: its
     * host check can wait up to 30 minutes on a held Tailscale sign-in, which it then offers.
     */
    fun waiting(retry: AutoRetry) {
        if (tile.disposed || tile.routeClosed) return
        tile.state =
            when (val shown = tile.state) {
                is TerminalUiState.Failed -> shown.copy(retry = retry)
                is TerminalUiState.Reconnecting -> shown.copy(retry = retry)
                TerminalUiState.Attaching,
                is TerminalUiState.Closed ->
                    when {
                        retry.offline -> TerminalUiState.Failed("No network.", retry)
                        shown is TerminalUiState.Closed -> TerminalUiState.Attaching
                        else -> return
                    }
                else -> return
            }
    }

    /** The workspace is attempting this tile's connection now: its host check, then the attach. */
    fun attempting() = waiting(AutoRetry())

    /**
     * Ends a reconnect as the tile goes live, unless the tile's output is [suspended], which leaves
     * the reconnect to the tile's reveal. Returns how long the reconnect took from its attempt's
     * start, when it ends.
     */
    fun resume(suspended: Boolean): Long? {
        val durationMillis =
            (resumeState as? TerminalResumeState.Reconnecting)
                ?.takeUnless { suspended }
                ?.let { state -> (monotonicMillis() - state.startedAtMillis).coerceAtLeast(0) }
        if (!suspended) resumeState = TerminalResumeState.Foreground
        return durationMillis
    }

    /**
     * Tells the owner that the tile needs no attempt, and reports [resumedInMillis], how long a
     * reconnect took, when the tile's going live ended one.
     */
    fun live(resumedInMillis: Long? = null) {
        owner.recoveryEnded(null)
        // Observability must never change lifecycle state. The production
        // reporter is Log.i; tests inject a recorder or no-op.
        resumedInMillis?.let { duration -> runCatching { freshLiveReporter(duration) } }
    }

    /**
     * Tells the owner that an attempt failed: one that the owner retries when [retryable], else one
     * that waits for the user.
     */
    fun failed(retryable: Boolean) = owner.recoveryEnded(retryable)

    /**
     * The frame that a failure leaves shown: a reconnect's stale frame, else the live tile's, from
     * now; none for a tile that was neither.
     */
    fun staleOnFailure(): StaleTerminal? =
        stale ?: (tile.state as? TerminalUiState.Live)?.let { StaleTerminal(it, wallClockMillis()) }

    /**
     * Starts a reconnect from [stale] after a failure, and shows it with the failure's [error],
     * [retry], [gone], and [waitsForChoice].
     */
    fun reconnect(
        stale: StaleTerminal,
        error: String,
        retry: AutoRetry?,
        gone: TargetLoss?,
        waitsForChoice: Boolean,
    ) {
        resumeState = TerminalResumeState.Reconnecting(stale, monotonicMillis())
        showStale(
            stale,
            inFlight = false,
            error = error,
            retry = retry,
            gone = gone,
            waitsForChoice = waitsForChoice,
        )
    }

    /**
     * Shows the tile reconnecting from [stale]: [inFlight] while an attempt runs, else after a
     * failure, with its [error], [retry], [gone], and [waitsForChoice].
     */
    fun showStale(
        stale: StaleTerminal,
        inFlight: Boolean,
        error: String? = null,
        retry: AutoRetry? = null,
        gone: TargetLoss? = null,
        waitsForChoice: Boolean = false,
    ) {
        tile.state =
            TerminalUiState.Reconnecting(
                lastLive = stale.live,
                staleSinceEpochMillis = stale.sinceEpochMillis,
                inFlight = inFlight,
                errorMessage = error,
                retry = retry,
                gone = gone,
                waitsForChoice = waitsForChoice,
            )
    }

    /** Ends any reconnect, as the tile's route closes. */
    fun close() {
        resumeState = TerminalResumeState.Closed
    }
}
