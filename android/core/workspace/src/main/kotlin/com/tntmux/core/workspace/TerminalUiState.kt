package com.tntmux.core.workspace

import com.tntmux.core.connections.TrustPromptState
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.HostKeyFirstContact

/** Flow-control state of a live tile's panes. */
enum class FlowControlStatus {
    /** No pane in the window is paused by tmux flow control. */
    NONE,

    /** A brief pause is settling before automatic resume; no pill is shown yet. */
    RECOVERING,

    /**
     * Sustained output flood: periodic snapshots keep the screen updating while tmux pauses live
     * output, and the tile auto-resumes once output settles.
     */
    THROTTLED,

    /** Automated flow-control recovery failed and waits for a manual Continue action. */
    FAILED,
}

sealed interface TerminalUiState {
    data object Attaching : TerminalUiState

    data class TrustPrompt(
        val contact: HostKeyFirstContact,
    ) : TerminalUiState {
        val dialogState: TrustPromptState
            get() = TrustPromptState(contact)
    }

    data class HardFail(
        val host: String,
        val port: UShort,
        val algorithm: String,
        val expected: List<String>,
        val presented: String,
        val revoked: Boolean = false,
    ) : TerminalUiState

    data class Live(
        val sessionName: String,
        val paneId: ULong,
        val paused: Boolean,
        val flowControl: FlowControlStatus =
            if (paused) FlowControlStatus.FAILED else FlowControlStatus.NONE,
    ) : TerminalUiState

    data class Reconnecting(
        val lastLive: Live,
        val staleSinceEpochMillis: Long,
        val inFlight: Boolean,
        val errorMessage: String? = null,
        /**
         * Set while the workspace retries this tile by itself ([errorMessage] says why it failed).
         */
        val retry: AutoRetry? = null,
        /** What its target lost, when that is why it failed. */
        val gone: TargetLoss? = null,
        /**
         * Its binding needs choosing again (its host's settings changed): `Retry` can't help, but
         * `Choose session` can.
         */
        val waitsForChoice: Boolean = false,
    ) : TerminalUiState

    data class Closed(val reason: CloseReason, val stale: StaleTerminal? = null) : TerminalUiState

    /**
     * [retry] is set while the workspace retries this tile by itself, null while the failure waits
     * for the user; [gone], what its target lost, when that is why; [waitsForChoice], when only
     * choosing its session again can help.
     */
    data class Failed(
        val message: String,
        val retry: AutoRetry? = null,
        val gone: TargetLoss? = null,
        val waitsForChoice: Boolean = false,
    ) : TerminalUiState
}

/**
 * What a tile's tmux target lost: its session, which no longer runs (a reboot, a killed server or
 * session) or was replaced by another generation under the same ids; or only its window, its
 * session still running. Either waits for the user to choose another target or close the tile:
 * retrying can't bring it back.
 */
enum class TargetLoss {
    SESSION,
    WINDOW,
}

/**
 * A tile's automatic retry: its next attempt at [nextAttemptAtMillis] (the workspace's monotonic
 * clock), or an attempt under way (null); [offline] while it waits for a network instead.
 */
data class AutoRetry(val nextAttemptAtMillis: Long? = null, val offline: Boolean = false)

data class StaleTerminal(
    val live: TerminalUiState.Live,
    val sinceEpochMillis: Long,
)

enum class PasteRequestResult {
    QUEUED,
    NO_TEXT,
    TOO_LARGE,
    BUSY,
    NOT_LIVE,
}

/** A stale tile whose failure waits for the user: nothing retries it until they do. */
fun waitsForUser(state: TerminalUiState.Reconnecting) =
    state.retry == null && state.errorMessage != null

/**
 * Wall-clock disconnect epoch (`sinceEpochMillis`) of a stale terminal that still holds retained
 * buffers, or null when live or without retained buffers.
 */
fun TerminalUiState?.staleEpochMillis(): Long? =
    when (this) {
        is TerminalUiState.Reconnecting -> staleSinceEpochMillis
        is TerminalUiState.Closed -> stale?.sinceEpochMillis
        else -> null
    }
