package com.tntmux.feature.desktop

import com.tntmux.core.connections.TerminalWindow
import com.tntmux.core.workspace.AutoRetry
import com.tntmux.core.workspace.FlowControlStatus
import com.tntmux.core.workspace.GridUpdateState
import com.tntmux.core.workspace.TargetLoss
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.waitsForUser
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** What a tap on a control in a tile's body or notices does. */
internal enum class TileAction {
    RESUME,
    CHOOSE_SESSION,
    RETRY,
    HOST_SETTINGS,
    SIGN_IN,
    CONTINUE_OUTPUT,
    EXIT_TMUX_MODE,
    RETRY_SIZING,
    LIVE,
    CLOSE,
    HIDE_OVERLAY,
    SHOW_OVERLAY,
}

/**
 * A control drawn in a tile: its [action], and for Live the [pane] it returns to the live screen.
 */
internal data class TileControl(val action: TileAction, val pane: ULong? = null)

/**
 * A control in a tile's body: its [label], filled when [primary] (Material's Button) else a text
 * button, acting while [enabled].
 */
internal data class TileButton(
    val action: TileAction,
    val label: String,
    val primary: Boolean = false,
    val enabled: Boolean = true,
)

/**
 * A tile's body: a terminal's message or page, or the offline message, where no live terminal
 * shows. A body also shows over a stale terminal ([overlay]: the reconnect status, in white on a
 * dark scrim). It shows its [title] in Material's large title style, or its small headline style on
 * the [headline] pages, in the error color when [alert]. Then come the [lines], an automatic
 * retry's [status], a sign-in prompt for [signIn]'s link, and the [buttons], in a row or [stacked]
 * one under another. The [status] is one line, and it reads aloud under one name as it counts down.
 */
internal data class TileBody(
    val title: String?,
    val lines: List<String>,
    val buttons: List<TileButton> = emptyList(),
    val status: String? = null,
    val signIn: String? = null,
    val headline: Boolean = false,
    val alert: Boolean = false,
    val overlay: Boolean = false,
    val stacked: Boolean = false,
)

/**
 * What a tile's body names when its target has gone: its session and window as last chosen (null if
 * unknown), and its host.
 */
internal data class TileTarget(val session: String?, val window: String?, val host: String)

/**
 * How a stale frame's time shows: the local [zone], and the [locale]'s short time (and date, on
 * another day), in the phone's 12- or 24-hour setting where known ([hour24]).
 */
internal data class StaleClock(
    val wallMillis: Long,
    val zone: ZoneId = ZoneId.systemDefault(),
    val locale: Locale = Locale.getDefault(),
    val hour24: Boolean? = null,
)

/**
 * A tile's window's name as last listed among its terminal's [windows], else the name it was
 * [chosen] by.
 */
internal fun lastWindowName(
    windowId: ULong?,
    chosen: String?,
    windows: List<TerminalWindow>,
): String? = windows.firstOrNull { it.id == windowId }?.name?.ifBlank { null } ?: chosen

/**
 * Returns what a tile's body says. With no terminal ([connected] false), it's the offline body:
 * [attention] or `Disconnected`, with Resume and Choose session, which act while [editable].
 * Otherwise, it's the message for the terminal's [state]: nothing for a live terminal, or while the
 * tile isn't in the [foreground].
 *
 * [signIn] is the host's held Tailscale sign-in link, if any. Each body whose connection attempt
 * may wait on the sign-in offers it, with Choose session while attaching, so a sign-in held for up
 * to 30 minutes never leaves the tile without a way out. A closed terminal's body doesn't: its
 * Retry attempts first, and then offers it. The sign-in prompt says what the wait is, so no other
 * line takes the tile's room.
 *
 * A body whose binding needs choosing again offers no Retry. A tile that the workspace retries by
 * itself says what its retry is doing as of [nowMillis] (the workspace's monotonic clock), and
 * offers Retry now while it counts down. A tile whose [target] has gone says so, naming the target,
 * with Reconnect… (its reconnect sheet) and Close tile. A stale frame says when it was last live,
 * by the [clock], which no other body reads.
 */
internal fun DesktopStrings.tileBody(
    connected: Boolean,
    state: TerminalUiState?,
    foreground: Boolean,
    attention: String?,
    signIn: String?,
    editable: Boolean,
    nowMillis: Long = 0L,
    target: TileTarget? = null,
    clock: () -> StaleClock,
): TileBody? {
    // The offline body is a column: its message, then each button under it.
    if (!connected)
        return TileBody(
            null,
            listOf(attention ?: disconnected),
            listOf(
                TileButton(TileAction.RESUME, resume, enabled = editable),
                TileButton(TileAction.CHOOSE_SESSION, chooseSession, enabled = editable),
            ),
            stacked = true,
        )
    if (!foreground) return null
    return when (state) {
        null,
        is TerminalUiState.Live -> null
        TerminalUiState.Attaching ->
            if (signIn == null)
                TileBody(
                    attachingTerminal,
                    listOf(attachingSnapshot),
                )
            else
                TileBody(
                    tailscaleSignInNeeded,
                    emptyList(),
                    listOf(TileButton(TileAction.CHOOSE_SESSION, chooseSession)),
                    signIn = signIn,
                )
        is TerminalUiState.TrustPrompt ->
            TileBody(
                verifyingHost,
                listOf(trustPromptBody),
            )
        is TerminalUiState.HardFail ->
            TileBody(
                if (state.revoked) revokedHostKey else hostKeyMismatch,
                listOfNotNull(
                    "${state.host}:${state.port}",
                    resources.getString(R.string.desktop_key_type, state.algorithm),
                    state.expected
                        .takeIf { it.isNotEmpty() }
                        ?.let { resources.getString(R.string.desktop_pinned, it.joinToString()) },
                    resources.getString(R.string.desktop_presented, state.presented),
                    if (state.revoked) revokedKeyWarning else changedKeyWarning,
                ),
                listOf(TileButton(TileAction.HOST_SETTINGS, openHostKeySettings)),
                headline = true,
                alert = true,
            )
        is TerminalUiState.Reconnecting ->
            state.gone?.let {
                goneBody(it, target, lastUpdated(state.staleSinceEpochMillis, clock()))
            }
                ?: TileBody(
                    if (waitsForUser(state)) terminalUnavailable else reconnectingTerminal,
                    listOf(
                        lastUpdated(state.staleSinceEpochMillis, clock()),
                        state.errorMessage
                            ?: if (state.inFlight) reconnectingSnapshot else backgroundTerminal,
                    ),
                    listOfNotNull(
                        TileButton(TileAction.CHOOSE_SESSION, chooseSession),
                        state.retry?.let { retryNow(it, nowMillis) }
                            ?: TileButton(TileAction.RETRY, retryReconnect, primary = true).takeIf {
                                state.errorMessage != null && !state.waitsForChoice
                            },
                        TileButton(TileAction.HIDE_OVERLAY, hideOverlay),
                    ),
                    status = state.retry?.let { retryStatus(it, nowMillis) },
                    signIn = signIn,
                    headline = true,
                    overlay = true,
                )
        is TerminalUiState.Closed -> {
            val staleLine = state.stale?.let { lastUpdated(it.sinceEpochMillis, clock()) }
            val hasOverlay = staleLine != null
            TileBody(
                terminalClosed,
                listOfNotNull(
                    when (state.reason) {
                        com.tntmux.ffi.CloseReason.DETACHED -> clientDetached
                        com.tntmux.ffi.CloseReason.REMOTE_EXIT -> remoteClientExited
                        com.tntmux.ffi.CloseReason.TRANSPORT_LOST -> sshLost
                    },
                    staleLine,
                ),
                listOfNotNull(
                    TileButton(TileAction.RETRY, retry, primary = true),
                    TileButton(TileAction.CHOOSE_SESSION, chooseSession),
                    TileButton(TileAction.HIDE_OVERLAY, hideOverlay).takeIf { hasOverlay },
                ),
                headline = hasOverlay,
                overlay = hasOverlay,
            )
        }
        is TerminalUiState.Failed ->
            state.gone?.let { goneBody(it, target, null) }
                ?: state.retry?.let { retry ->
                    TileBody(
                        reconnecting,
                        listOf(state.message),
                        listOf(
                            retryNow(retry, nowMillis),
                            TileButton(TileAction.CHOOSE_SESSION, chooseSession),
                        ),
                        status = retryStatus(retry, nowMillis),
                        signIn = signIn,
                    )
                }
                ?: TileBody(
                    terminalUnavailable,
                    listOf(state.message),
                    listOfNotNull(
                        TileButton(TileAction.RETRY, retry, primary = true).takeUnless {
                            state.waitsForChoice
                        },
                        TileButton(TileAction.CHOOSE_SESSION, chooseSession),
                    ),
                    signIn = signIn,
                )
    }
}

/**
 * A tile whose target lost [loss]: what has gone, by name where known, then when its [stale] frame
 * was last live, and Reconnect… (first: what the user came to do) and Close tile. No Retry: the
 * target can't come back.
 */
private fun DesktopStrings.goneBody(
    loss: TargetLoss,
    target: TileTarget?,
    stale: String?,
): TileBody {
    val session = target?.session?.takeIf { it.isNotBlank() }
    val window = target?.window?.takeIf { it.isNotBlank() }
    val host = target?.host?.takeIf { it.isNotBlank() }
    val line =
        when (loss) {
            // Neutral: a session of the same name may be running again, and a window may have moved
            // to another session.
            TargetLoss.SESSION ->
                when {
                    session != null && host != null ->
                        resources.getString(
                            R.string.desktop_named_session_ended_on_host,
                            session,
                            host,
                        )
                    session != null ->
                        resources.getString(R.string.desktop_named_session_ended, session)
                    host != null ->
                        resources.getString(R.string.desktop_session_ended_on_host, host)
                    else -> tmuxSessionEnded
                }
            TargetLoss.WINDOW ->
                when {
                    window != null && session != null ->
                        resources.getString(
                            R.string.desktop_named_window_left_session,
                            window,
                            session,
                        )
                    window != null -> resources.getString(R.string.desktop_window_is_gone, window)
                    else -> unnamedWindowGone
                }
        }
    return TileBody(
        if (loss == TargetLoss.SESSION) sessionGone else windowGone,
        listOfNotNull(line, stale),
        listOfNotNull(
            TileButton(TileAction.CHOOSE_SESSION, reconnectMenu, primary = true),
            TileButton(TileAction.CLOSE, closeTile),
            TileButton(TileAction.HIDE_OVERLAY, hideOverlay).takeIf { stale != null },
        ),
        headline = stale != null,
        overlay = stale != null,
    )
}

/**
 * When a stale frame was last live ([sinceMillis], wall clock), in local time: the time, with the
 * date if not today.
 */
internal fun DesktopStrings.lastUpdated(sinceMillis: Long, clock: StaleClock): String {
    val since = Instant.ofEpochMilli(sinceMillis).atZone(clock.zone)
    val sameDay =
        since.toLocalDate() ==
            Instant.ofEpochMilli(clock.wallMillis).atZone(clock.zone).toLocalDate()
    val time =
        when (clock.hour24) {
            null -> DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(clock.locale)
            true -> DateTimeFormatter.ofPattern("HH:mm", clock.locale)
            false -> DateTimeFormatter.ofPattern("h:mm a", clock.locale)
        }
    val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(clock.locale)
    return if (sameDay) resources.getString(R.string.desktop_last_updated_time, since.format(time))
    else
        resources.getString(
            R.string.desktop_last_updated_date_time,
            since.format(date),
            since.format(time),
        )
}

/**
 * Whether an automatic [retry] counts down to its next attempt at [nowMillis] (not attempting, nor
 * waiting for a network).
 */
private fun countingDown(retry: AutoRetry, nowMillis: Long): Boolean =
    !retry.offline && retry.nextAttemptAtMillis?.let { it > nowMillis } == true

/**
 * What an automatic [retry] is doing at [nowMillis]: waiting for a network, counting down in whole
 * seconds, or connecting.
 */
internal fun DesktopStrings.retryStatus(retry: AutoRetry, nowMillis: Long): String =
    when {
        retry.offline -> waitingForANetwork
        countingDown(retry, nowMillis) ->
            resources.getString(
                R.string.desktop_next_attempt_seconds,
                (retry.nextAttemptAtMillis!! - nowMillis + 999) / 1_000,
            )
        else -> connecting
    }

/**
 * Retry now, which brings the next attempt forward; only while counting down, but always in place
 * so nothing moves under a tap.
 */
private fun DesktopStrings.retryNow(retry: AutoRetry, nowMillis: Long) =
    TileButton(
        TileAction.RETRY,
        retryNow,
        primary = true,
        enabled = countingDown(retry, nowMillis),
    )

/**
 * When [state]'s countdown next shows another second after [nowMillis], or null with none counting
 * down.
 */
internal fun nextRetryTick(state: TerminalUiState?, nowMillis: Long): Long? {
    val retry =
        (state as? TerminalUiState.Failed)?.retry
            ?: (state as? TerminalUiState.Reconnecting)?.retry
            ?: return null
    if (!countingDown(retry, nowMillis)) return null
    val remaining = retry.nextAttemptAtMillis!! - nowMillis
    // The shown seconds round up, so they change once the remainder crosses the next whole second
    // below it.
    return nowMillis + ((remaining - 1) % 1_000) + 1
}

/**
 * A notice at the top of a live tile's terminal: its [text], or a [button] alone, or both. When
 * [banner] is true, it renders as a full-width high-contrast banner across the tile's content.
 */
internal data class TileNotice(
    val text: String?,
    val button: TileButton? = null,
    val banner: Boolean = false,
    val retryStatus: Boolean = false,
)

/**
 * Compact top notice shown over a disconnected tile when the user hides its reconnect overlay so
 * the retained terminal remains visible and scrollable, with a Show button to restore the overlay.
 */
internal fun DesktopStrings.disconnectedNotice(
    state: TerminalUiState,
    nowMillis: Long,
): TileNotice {
    val label =
        when (state) {
            is TerminalUiState.Reconnecting -> {
                val retry = state.retry
                when {
                    state.gone == TargetLoss.SESSION -> sessionGone
                    state.gone == TargetLoss.WINDOW -> windowGone
                    retry?.offline == true -> offline
                    retry != null -> reconnectingCompact(retryStatus(retry, nowMillis))
                    state.inFlight -> reconnectingCompact(connecting)
                    else -> disconnected
                }
            }
            is TerminalUiState.Closed -> terminalClosed
            else -> disconnected
        }
    val hasRetryStatus =
        state is TerminalUiState.Reconnecting &&
            state.gone == null &&
            (state.retry != null || state.inFlight)
    return TileNotice(
        label,
        TileButton(TileAction.SHOW_OVERLAY, show),
        retryStatus = hasRetryStatus,
    )
}

/**
 * Returns a live tile's notices, in a compact column: `Refreshing…`, a prominent tmux-mode banner
 * with `Exit tmux mode` while [inTmuxMode], a compact `Throttled` / `Resume` pill during sustained
 * flow-control throttling or `Continue output` if automated recovery failed, a sizing failure with
 * `Retry sizing` or `Sizing…`, a pane-focus error, a pane-edit failure, and `Updating panes…`.
 * Buttons act while the terminal is [interactive].
 */
internal fun DesktopStrings.tileNotices(
    refreshing: Boolean,
    paused: Boolean,
    interactive: Boolean,
    sizing: GridUpdateState?,
    focusError: String?,
    paneEdit: GridUpdateState?,
    inTmuxMode: Boolean = false,
    tmuxMode: String? = null,
    flowControl: FlowControlStatus =
        if (paused) FlowControlStatus.FAILED else FlowControlStatus.NONE,
): List<TileNotice> =
    listOfNotNull(
        if (refreshing) TileNotice(refreshingLabel) else null,
        if (inTmuxMode)
            TileNotice(
                tmuxModeNotice(tmuxMode),
                TileButton(
                    TileAction.EXIT_TMUX_MODE,
                    exitTmuxMode,
                    primary = true,
                    enabled = interactive,
                ),
                banner = true,
            )
        else null,
        when (flowControl) {
            FlowControlStatus.THROTTLED ->
                TileNotice(
                    throttled,
                    TileButton(
                        TileAction.CONTINUE_OUTPUT,
                        resume,
                        enabled = interactive,
                    ),
                )
            FlowControlStatus.FAILED ->
                TileNotice(
                    null,
                    TileButton(
                        TileAction.CONTINUE_OUTPUT,
                        continueOutput,
                        primary = true,
                        enabled = interactive,
                    ),
                )
            FlowControlStatus.NONE,
            FlowControlStatus.RECOVERING -> null
        },
        sizing?.error?.let {
            TileNotice(
                resources.getString(R.string.desktop_sizing_failed, it),
                TileButton(TileAction.RETRY_SIZING, retrySizing, enabled = interactive),
            )
        } ?: TileNotice(sizingPending).takeIf { sizing?.pending == true },
        focusError?.let { TileNotice(it) },
        paneEdit?.error?.let {
            TileNotice(resources.getString(R.string.desktop_pane_edit_failed, it))
        },
        TileNotice(updatingPanes).takeIf { paneEdit?.pending == true },
    )
