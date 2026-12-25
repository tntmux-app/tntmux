package com.tntmux.feature.desktop

import com.tntmux.core.connections.TerminalWindow
import com.tntmux.core.workspace.AutoRetry
import com.tntmux.core.workspace.GridUpdateState
import com.tntmux.core.workspace.TargetLoss
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.HostKeyFirstContact
import java.time.ZoneOffset
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A tile's body and notices for each of its states. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class TileBodyTest {
    private val strings by lazy { DesktopStrings(RuntimeEnvironment.getApplication().resources) }

    private val live = TerminalUiState.Live("main", 7u, paused = false)

    // The clock a stale frame's time reads.
    private val staleClock = { StaleClock(1_000, ZoneOffset.UTC, Locale.US) }

    @Test
    fun aTileWithNoTerminalOffersResumeAndChooseSessionWhileItCanBeEdited() {
        assertEquals(
            TileBody(
                null,
                listOf("Disconnected"),
                listOf(
                    TileButton(TileAction.RESUME, "Resume"),
                    TileButton(TileAction.CHOOSE_SESSION, "Choose session"),
                ),
                stacked = true,
            ),
            strings.tileBody(false, null, true, null, null, editable = true, clock = staleClock),
        )
        // Why it is offline, when known; and nothing acts while exiting.
        val exiting =
            strings.tileBody(
                false,
                null,
                true,
                "Saved host is missing. Choose a host/session.",
                null,
                editable = false,
                clock = staleClock,
            )!!
        assertEquals(listOf("Saved host is missing. Choose a host/session."), exiting.lines)
        assertTrue(exiting.buttons.none { it.enabled })
    }

    @Test
    fun eachTerminalStateShowsItsBodyAndALiveOneShowsNone() {
        // A live terminal, or one not presented in the foreground, shows no body.
        assertNull(strings.tileBody(true, live, true, null, null, true, clock = staleClock))
        assertNull(
            strings.tileBody(
                true,
                TerminalUiState.Attaching,
                false,
                null,
                null,
                true,
                clock = staleClock,
            ),
        )
        assertNull(strings.tileBody(true, null, true, null, null, true, clock = staleClock))
        assertEquals(
            TileBody(
                "Attaching terminal…",
                listOf("Connecting and loading the server-canonical screen."),
            ),
            strings.tileBody(
                true,
                TerminalUiState.Attaching,
                true,
                null,
                null,
                true,
                clock = staleClock,
            ),
        )
        assertEquals(
            TileBody(
                "Tailscale sign-in needed",
                emptyList(),
                listOf(TileButton(TileAction.CHOOSE_SESSION, "Choose session")),
                signIn = "https://login",
            ),
            strings.tileBody(
                true,
                TerminalUiState.Attaching,
                true,
                null,
                "https://login",
                true,
                clock = staleClock,
            ),
        )
        val contact =
            HostKeyFirstContact(
                "host",
                22u,
                "ssh-ed25519",
                "SHA256:first",
                "ssh-ed25519 key",
                emptyList(),
            )
        assertEquals(
            TileBody(
                "Verifying host",
                listOf("Connection is paused until you make a trust decision."),
            ),
            strings.tileBody(
                true,
                TerminalUiState.TrustPrompt(contact),
                true,
                null,
                null,
                true,
                clock = staleClock,
            ),
        )
        // The host key pages: a headline in the error color, the keys, and Host key settings.
        val changed =
            strings.tileBody(
                true,
                TerminalUiState.HardFail(
                    "host",
                    22u,
                    "ssh-ed25519",
                    listOf("SHA256:old"),
                    "SHA256:new",
                ),
                true,
                null,
                null,
                true,
                clock = staleClock,
            )!!
        assertEquals(
            TileBody(
                "Host key mismatch",
                listOf(
                    "host:22",
                    "Key type: ssh-ed25519",
                    "Pinned: SHA256:old",
                    "Presented: SHA256:new",
                    "The server key changed. This can indicate interception. The connection was refused.",
                ),
                listOf(TileButton(TileAction.HOST_SETTINGS, "Host key settings")),
                headline = true,
                alert = true,
            ),
            changed,
        )
        val revoked =
            strings.tileBody(
                true,
                TerminalUiState.HardFail(
                    "host",
                    22u,
                    "ssh-rsa",
                    emptyList(),
                    "SHA256:new",
                    revoked = true,
                ),
                true,
                null,
                null,
                true,
                clock = staleClock,
            )!!
        assertEquals("Revoked host key", revoked.title)
        assertEquals(
            listOf(
                "host:22",
                "Key type: ssh-rsa",
                "Presented: SHA256:new",
                "This key is explicitly revoked. The connection was refused.",
            ),
            revoked.lines,
        )
        // Reconnecting: over the stale frame, which says when it was last live; Retry reconnect
        // only once it failed.
        val since = strings.lastUpdated(1_000, staleClock())
        val hide = TileButton(TileAction.HIDE_OVERLAY, "Hide")
        assertEquals(
            TileBody(
                "Reconnecting terminal",
                listOf(since, "Connecting and loading a fresh server snapshot…"),
                listOf(TileButton(TileAction.CHOOSE_SESSION, "Choose session"), hide),
                headline = true,
                overlay = true,
            ),
            strings.tileBody(
                true,
                TerminalUiState.Reconnecting(live, 1_000, inFlight = true),
                true,
                null,
                null,
                true,
                clock = staleClock,
            ),
        )
        assertEquals(
            listOf(since, "The app is backgrounded. This terminal is not live."),
            strings
                .tileBody(
                    true,
                    TerminalUiState.Reconnecting(live, 1_000, inFlight = false),
                    true,
                    null,
                    null,
                    true,
                    clock = staleClock,
                )!!
                .lines,
        )
        val failed =
            strings.tileBody(
                true,
                TerminalUiState.Reconnecting(live, 1_000, false, "Network unreachable"),
                true,
                null,
                "https://login",
                true,
                clock = staleClock,
            )!!
        // Nothing retries it until the user does, so it's unavailable, over its stale frame.
        assertEquals("Terminal unavailable", failed.title)
        assertTrue(failed.overlay)
        assertEquals(listOf(since, "Network unreachable"), failed.lines)
        assertEquals(
            listOf(
                TileButton(TileAction.CHOOSE_SESSION, "Choose session"),
                TileButton(TileAction.RETRY, "Retry reconnect", primary = true),
                hide,
            ),
            failed.buttons,
        )
        assertEquals("https://login", failed.signIn)
        // Closed, with its reason; unavailable, with its message and any sign-in.
        val retry =
            listOf(
                TileButton(TileAction.RETRY, "Retry", primary = true),
                TileButton(TileAction.CHOOSE_SESSION, "Choose session"),
            )
        assertEquals(
            TileBody("Terminal closed", listOf("The tmux client detached."), retry),
            strings.tileBody(
                true,
                TerminalUiState.Closed(CloseReason.DETACHED),
                true,
                null,
                null,
                true,
                clock = staleClock,
            ),
        )
        assertEquals(
            listOf("The remote tmux client exited."),
            strings
                .tileBody(
                    true,
                    TerminalUiState.Closed(CloseReason.REMOTE_EXIT),
                    true,
                    null,
                    null,
                    true,
                    clock = staleClock,
                )!!
                .lines,
        )
        assertEquals(
            listOf("The SSH connection was lost."),
            strings
                .tileBody(
                    true,
                    TerminalUiState.Closed(CloseReason.TRANSPORT_LOST),
                    true,
                    null,
                    null,
                    true,
                    clock = staleClock,
                )!!
                .lines,
        )
        assertEquals(
            TileBody(
                "Terminal unavailable",
                listOf("Host unreachable"),
                retry,
                signIn = "https://login",
            ),
            strings.tileBody(
                true,
                TerminalUiState.Failed("Host unreachable"),
                true,
                null,
                "https://login",
                true,
                clock = staleClock,
            ),
        )
    }

    // A held Tailscale login (up to 30 minutes) shows where the tile attempts its connection, with
    // Choose session,
    // its way out, while attaching; a closed tile keeps its Retry in reach (its retry attempts,
    // then offers it). A binding that
    // needs choosing again (its host's settings changed) offers no Retry, which can't help.
    @Test
    fun aHeldSignInShowsWhereverTheTileWaitsAndRetryOnlyWhereItHelps() {
        val choose = TileButton(TileAction.CHOOSE_SESSION, "Choose session")
        assertEquals(
            TileBody(
                "Terminal closed",
                listOf("The remote tmux client exited."),
                listOf(TileButton(TileAction.RETRY, "Retry", primary = true), choose),
            ),
            strings.tileBody(
                true,
                TerminalUiState.Closed(CloseReason.REMOTE_EXIT),
                true,
                null,
                "https://login",
                true,
                clock = staleClock,
            ),
        )
        val changed = "Host settings changed. Choose a session again."
        assertEquals(
            TileBody("Terminal unavailable", listOf(changed), listOf(choose)),
            strings.tileBody(
                true,
                TerminalUiState.Failed(changed, waitsForChoice = true),
                true,
                null,
                null,
                true,
                clock = staleClock,
            ),
        )
        val stale =
            strings.tileBody(
                true,
                TerminalUiState.Reconnecting(live, 1_000, false, changed, waitsForChoice = true),
                true,
                null,
                null,
                true,
                clock = staleClock,
            )!!
        assertEquals("Terminal unavailable", stale.title)
        assertEquals(listOf(choose, TileButton(TileAction.HIDE_OVERLAY, "Hide")), stale.buttons)
    }

    @Test
    fun aTileWhoseTargetHasGoneSaysWhatWentAndOffersReconnectAndCloseTileButNoRetry() {
        // A reboot, a killed server or session, or a closed window. Retrying can't bring it back.
        val actions =
            listOf(
                TileButton(TileAction.CHOOSE_SESSION, "Reconnect…", primary = true),
                TileButton(TileAction.CLOSE, "Close tile"),
            )
        val named = TileTarget("work", "build", "devbox")
        assertEquals(
            TileBody("Session gone", listOf("Session “work” on devbox has ended."), actions),
            strings.tileBody(
                true,
                TerminalUiState.Failed(
                    "This tmux session no longer exists.",
                    gone = TargetLoss.SESSION,
                ),
                true,
                null,
                null,
                true,
                target = named,
                clock = staleClock,
            ),
        )
        assertEquals(
            TileBody("Window gone", listOf("Window “build” is no longer in “work”."), actions),
            strings.tileBody(
                true,
                TerminalUiState.Failed(
                    "This tmux window no longer exists.",
                    gone = TargetLoss.WINDOW,
                ),
                true,
                null,
                null,
                true,
                target = named,
                clock = staleClock,
            ),
        )
        // Names it doesn't know (blank counts as unknown) fall back to plainer words.
        fun lines(loss: TargetLoss, target: TileTarget?) =
            strings
                .tileBody(
                    true,
                    TerminalUiState.Failed("gone", gone = loss),
                    true,
                    null,
                    null,
                    true,
                    target = target,
                    clock = staleClock,
                )!!
                .lines
        assertEquals(
            listOf("Its tmux session on devbox has ended."),
            lines(TargetLoss.SESSION, TileTarget(" ", null, "devbox")),
        )
        assertEquals(listOf("Its tmux session has ended."), lines(TargetLoss.SESSION, null))
        assertEquals(
            listOf("Window “build” is gone."),
            lines(TargetLoss.WINDOW, TileTarget(null, "build", "devbox")),
        )
        assertEquals(
            listOf("Its tmux window is gone."),
            lines(TargetLoss.WINDOW, TileTarget("work", "", "")),
        )
        // Over its stale frame: a headline on the overlay, with when it was last live; still no
        // Retry.
        assertEquals(
            TileBody(
                "Session gone",
                listOf(
                    "Session “work” on devbox has ended.",
                    strings.lastUpdated(1_000, staleClock()),
                ),
                actions + TileButton(TileAction.HIDE_OVERLAY, "Hide"),
                headline = true,
                overlay = true,
            ),
            strings.tileBody(
                true,
                TerminalUiState.Reconnecting(
                    live,
                    1_000,
                    false,
                    "This tmux session no longer exists.",
                    gone = TargetLoss.SESSION,
                ),
                true,
                null,
                null,
                true,
                target = named,
                clock = staleClock,
            ),
        )
    }

    @Test
    fun aGoneWindowIsNamedAsLastListedElseAsChosen() {
        val listed = listOf(TerminalWindow(2u, "build"), TerminalWindow(3u, " "))
        assertEquals(
            listOf("build", "chosen", "chosen", null),
            listOf(
                lastWindowName(2u, "chosen", listed),
                lastWindowName(3u, "chosen", listed),
                lastWindowName(4u, "chosen", listed),
                lastWindowName(null, null, emptyList()),
            ),
        )
    }

    @Test
    fun aStaleFrameSaysWhenItWasLastLiveInLocalTime() {
        // Not an ISO instant: the time today, with the date on another day, in the phone's zone and
        // locale.
        val at = java.time.Instant.parse("2026-11-01T08:12:00Z").toEpochMilli()
        fun clock(
            now: String,
            zone: String = "UTC",
            locale: java.util.Locale = java.util.Locale.US,
        ) =
            StaleClock(
                java.time.Instant.parse(now).toEpochMilli(),
                java.time.ZoneId.of(zone),
                locale,
            )
        assertEquals(
            "Last updated 8:12\u202fAM",
            strings.lastUpdated(at, clock("2026-11-01T23:59:00Z")),
        )
        assertEquals(
            "Last updated Nov 1, 2026, 8:12\u202fAM",
            strings.lastUpdated(at, clock("2026-11-02T00:00:00Z")),
        )
        assertEquals(
            "Last updated 08:12",
            strings.lastUpdated(at, clock("2026-11-01T09:00:00Z", locale = java.util.Locale.UK)),
        )
        // The day is the local one: 08:12 UTC is 1 November in Los Angeles, a day before 2 November
        // there.
        assertEquals(
            "Last updated Nov 1, 2026, 1:12\u202fAM",
            strings.lastUpdated(at, clock("2026-11-02T09:00:00Z", "America/Los_Angeles")),
        )
        // The phone's 12- or 24-hour setting wins over the locale's.
        val today = clock("2026-11-01T23:59:00Z")
        assertEquals("Last updated 08:12", strings.lastUpdated(at, today.copy(hour24 = true)))
        assertEquals(
            "Last updated Nov 1, 2026, 08:12",
            strings.lastUpdated(at, clock("2026-11-02T00:00:00Z").copy(hour24 = true)),
        )
        assertEquals("Last updated 8:12 AM", strings.lastUpdated(at, today.copy(hour24 = false)))
    }

    @Test
    fun aTileThatRetriesByItselfCountsDownToItsNextAttemptAndOffersRetryNow() {
        // A retrying tile says why it failed and when it tries next, in whole seconds rounded up.
        val choose = TileButton(TileAction.CHOOSE_SESSION, "Choose session")
        fun now(enabled: Boolean) =
            TileButton(TileAction.RETRY, "Retry now", primary = true, enabled = enabled)
        val waiting =
            TerminalUiState.Failed(
                "The host could not be reached.",
                AutoRetry(nextAttemptAtMillis = 12_000),
            )
        assertEquals(
            TileBody(
                "Reconnecting",
                listOf("The host could not be reached."),
                listOf(now(true), choose),
                status = "Next attempt in 3 s.",
            ),
            strings.tileBody(
                true,
                waiting,
                true,
                null,
                null,
                true,
                nowMillis = 9_999,
                clock = staleClock,
            ),
        )
        assertEquals(
            "Next attempt in 2 s.",
            strings
                .tileBody(
                    true,
                    waiting,
                    true,
                    null,
                    null,
                    true,
                    nowMillis = 10_000,
                    clock = staleClock,
                )!!
                .status,
        )
        assertEquals(
            "Next attempt in 1 s.",
            strings
                .tileBody(
                    true,
                    waiting,
                    true,
                    null,
                    null,
                    true,
                    nowMillis = 11_999,
                    clock = staleClock,
                )!!
                .status,
        )
        // Due, or attempting: connecting, with Retry now still in place but off, so nothing moves
        // under a tap.
        assertEquals(
            TileBody(
                "Reconnecting",
                listOf("The host could not be reached."),
                listOf(now(false), choose),
                status = "Connecting…",
            ),
            strings.tileBody(
                true,
                waiting,
                true,
                null,
                null,
                true,
                nowMillis = 12_000,
                clock = staleClock,
            ),
        )
        assertEquals(
            "Connecting…",
            strings
                .tileBody(
                    true,
                    waiting.copy(retry = AutoRetry()),
                    true,
                    null,
                    null,
                    true,
                    nowMillis = 1,
                    clock = staleClock,
                )!!
                .status,
        )
        val offline =
            strings.tileBody(
                true,
                waiting.copy(retry = AutoRetry(offline = true)),
                true,
                null,
                "https://login",
                true,
                nowMillis = 1,
                clock = staleClock,
            )!!
        assertEquals("Waiting for a network.", offline.status)
        assertEquals(listOf(now(false), choose), offline.buttons)
        assertEquals("https://login", offline.signIn)
        // Over a stale screen: Retry now in place of Retry reconnect, the cause kept.
        val stale =
            TerminalUiState.Reconnecting(
                live,
                1_000,
                false,
                "The host connection was lost.",
                AutoRetry(nextAttemptAtMillis = 5_000),
            )
        val shown =
            strings.tileBody(
                true,
                stale,
                true,
                null,
                null,
                true,
                nowMillis = 4_000,
                clock = staleClock,
            )!!
        assertEquals("The host connection was lost.", shown.lines.last())
        assertEquals("Reconnecting terminal", shown.title)
        assertEquals("Next attempt in 1 s.", shown.status)
        assertEquals(
            listOf(choose, now(true), TileButton(TileAction.HIDE_OVERLAY, "Hide")),
            shown.buttons,
        )
        assertTrue(shown.overlay)
        assertNull(
            strings
                .tileBody(
                    true,
                    stale.copy(retry = null),
                    true,
                    null,
                    null,
                    true,
                    clock = staleClock,
                )!!
                .status,
        )
    }

    @Test
    fun aCountdownRedrawsExactlyWhenItsShownSecondChanges() {
        val at = { next: Long? ->
            TerminalUiState.Failed("lost", AutoRetry(nextAttemptAtMillis = next))
        }
        // 2.3 s left shows 3 s until 2 s are left; then each whole second.
        assertEquals(10_300L, nextRetryTick(at(12_300), 10_000))
        assertEquals(11_000L, nextRetryTick(at(12_000), 10_000))
        assertEquals(11_000L, nextRetryTick(at(12_000), 10_500))
        assertEquals(12_000L, nextRetryTick(at(12_000), 11_999))
        assertNull("due", nextRetryTick(at(12_000), 12_000))
        assertNull("attempting", nextRetryTick(at(null), 0))
        assertNull(
            "offline",
            nextRetryTick(TerminalUiState.Failed("lost", AutoRetry(5_000, offline = true)), 0),
        )
        assertEquals(
            1_000L,
            nextRetryTick(
                TerminalUiState.Reconnecting(live, 0, false, "lost", AutoRetry(3_000)),
                0,
            ),
        )
        assertNull(nextRetryTick(TerminalUiState.Failed("needs you"), 0))
        assertNull(nextRetryTick(TerminalUiState.Reconnecting(live, 0, false), 0))
        assertNull(nextRetryTick(live, 0))
        assertNull(nextRetryTick(null, 0))
    }

    @Test
    fun aLiveTileShowsNoticesForRefreshingPausedOutputAndPendingOrFailedChanges() {
        assertEquals(
            emptyList<TileNotice>(),
            strings.tileNotices(false, false, true, GridUpdateState(), null, GridUpdateState()),
        )
        assertEquals(
            emptyList<TileNotice>(),
            strings.tileNotices(false, false, true, null, null, null),
        )
        assertEquals(
            listOf(
                TileNotice("Refreshing…"),
                TileNotice(
                    null,
                    TileButton(
                        TileAction.CONTINUE_OUTPUT,
                        "Continue output",
                        primary = true,
                        enabled = false,
                    ),
                ),
                TileNotice(
                    "Sizing failed: too small",
                    TileButton(TileAction.RETRY_SIZING, "Retry sizing", enabled = false),
                ),
                TileNotice("Pane focus failed"),
                TileNotice("Pane edit failed: busy"),
            ),
            strings.tileNotices(
                refreshing = true,
                paused = true,
                interactive = false,
                sizing = GridUpdateState(error = "too small"),
                focusError = "Pane focus failed",
                paneEdit = GridUpdateState(error = "busy"),
            ),
        )
        assertEquals(
            listOf(TileNotice("Sizing…"), TileNotice("Updating panes…")),
            strings.tileNotices(
                false,
                false,
                true,
                GridUpdateState(pending = true),
                null,
                GridUpdateState(pending = true),
            ),
        )
        // Flow-control recovery stays quiet during Phase 1, shows a compact Throttled/Resume pill
        // during sustained floods, and escalates to Continue output on recovery failure.
        assertEquals(
            emptyList<TileNotice>(),
            strings.tileNotices(
                false,
                true,
                true,
                null,
                null,
                null,
                flowControl = com.tntmux.core.workspace.FlowControlStatus.RECOVERING,
            ),
        )
        assertEquals(
            listOf(
                TileNotice(
                    "Throttled",
                    TileButton(TileAction.CONTINUE_OUTPUT, "Resume", enabled = true),
                ),
            ),
            strings.tileNotices(
                false,
                true,
                true,
                null,
                null,
                null,
                flowControl = com.tntmux.core.workspace.FlowControlStatus.THROTTLED,
            ),
        )
        // tmux mode shows a prominent banner naming the mode and an Exit tmux mode button.
        for ((mode, label) in
            listOf(
                "copy-mode" to "tmux copy mode",
                "view-mode" to "tmux view mode",
                "tree-mode" to "tmux choose-tree",
                "buffer-mode" to "tmux buffer chooser",
                "client-mode" to "tmux client chooser",
                "clock-mode" to "tmux clock mode",
                "options-mode" to "tmux customize mode",
                "future-mode" to "tmux mode",
                null to "tmux mode",
            )) {
            assertEquals(
                listOf(
                    TileNotice(
                        "$label is active. tmux takes your keys instead of your program and doesn't display this mode here.",
                        TileButton(
                            TileAction.EXIT_TMUX_MODE,
                            "Exit tmux mode",
                            primary = true,
                            enabled = true,
                        ),
                        banner = true,
                    ),
                ),
                strings.tileNotices(
                    false,
                    false,
                    true,
                    null,
                    null,
                    null,
                    inTmuxMode = true,
                    tmuxMode = mode,
                ),
            )
        }
        assertFalse(
            strings
                .tileNotices(
                    false,
                    false,
                    interactive = false,
                    null,
                    null,
                    null,
                    inTmuxMode = true,
                    tmuxMode = "copy-mode",
                )
                .single()
                .button!!
                .enabled,
        )
    }

    @Test
    fun closedWithStaleBuffersShowsOverlayAndDisconnectedNoticeSummarizesEveryState() {
        val stale = com.tntmux.core.workspace.StaleTerminal(live, 1_000)
        val closed =
            strings.tileBody(
                true,
                TerminalUiState.Closed(CloseReason.REMOTE_EXIT, stale),
                true,
                null,
                null,
                true,
                clock = staleClock,
            )!!
        assertTrue(closed.overlay)
        assertTrue(closed.headline)
        assertEquals(
            listOf("The remote tmux client exited.", strings.lastUpdated(1_000, staleClock())),
            closed.lines,
        )
        assertEquals(
            listOf(
                TileButton(TileAction.RETRY, "Retry", primary = true),
                TileButton(TileAction.CHOOSE_SESSION, "Choose session"),
                TileButton(TileAction.HIDE_OVERLAY, "Hide"),
            ),
            closed.buttons,
        )

        val showButton = TileButton(TileAction.SHOW_OVERLAY, "Show")
        assertEquals(
            TileNotice("Reconnecting · Next attempt in 4 s.", showButton, retryStatus = true),
            strings.disconnectedNotice(
                TerminalUiState.Reconnecting(
                    live,
                    1_000,
                    false,
                    "lost",
                    AutoRetry(nextAttemptAtMillis = 5_000),
                ),
                nowMillis = 1_001,
            ),
        )
        assertEquals(
            TileNotice("Reconnecting · Connecting…", showButton, retryStatus = true),
            strings.disconnectedNotice(
                TerminalUiState.Reconnecting(
                    live,
                    1_000,
                    inFlight = true,
                    errorMessage = null,
                    retry = null,
                ),
                nowMillis = 1_001,
            ),
        )
        assertEquals(
            TileNotice("Offline", showButton, retryStatus = true),
            strings.disconnectedNotice(
                TerminalUiState.Reconnecting(live, 1_000, false, "lost", AutoRetry(offline = true)),
                nowMillis = 1_001,
            ),
        )
        assertEquals(
            TileNotice("Disconnected", showButton, retryStatus = false),
            strings.disconnectedNotice(
                TerminalUiState.Reconnecting(live, 1_000, false, "lost", retry = null),
                nowMillis = 1_001,
            ),
        )
        assertEquals(
            TileNotice("Session gone", showButton, retryStatus = false),
            strings.disconnectedNotice(
                TerminalUiState.Reconnecting(live, 1_000, false, "gone", gone = TargetLoss.SESSION),
                nowMillis = 1_001,
            ),
        )
        assertEquals(
            TileNotice("Window gone", showButton, retryStatus = false),
            strings.disconnectedNotice(
                TerminalUiState.Reconnecting(live, 1_000, false, "gone", gone = TargetLoss.WINDOW),
                nowMillis = 1_001,
            ),
        )
        assertEquals(
            TileNotice("Terminal closed", showButton, retryStatus = false),
            strings.disconnectedNotice(
                TerminalUiState.Closed(CloseReason.DETACHED, stale),
                nowMillis = 1_001,
            ),
        )
        assertEquals(
            TileNotice("Disconnected", showButton, retryStatus = false),
            strings.disconnectedNotice(TerminalUiState.Attaching, nowMillis = 1_001),
        )
    }
}
