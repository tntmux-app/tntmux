package com.tntmux.feature.desktop

import android.content.res.Resources
import android.util.LruCache
import com.tntmux.core.ui.R as UiR

/** Labels used while drawing or building accessibility nodes, resolved once per configuration. */
internal class DesktopStrings(val resources: Resources) {
    val attachingTerminal = resources.getString(R.string.desktop_attaching_terminal)
    val chooseSession = resources.getString(UiR.string.choose_session)
    val closeTile = resources.getString(R.string.desktop_close_tile)
    val connecting = resources.getString(R.string.desktop_connecting)
    val reconnectingSnapshot = resources.getString(R.string.desktop_reconnecting_snapshot)
    val attachingSnapshot = resources.getString(R.string.desktop_attaching_snapshot)
    val trustPromptBody = resources.getString(R.string.desktop_trust_prompt_body)
    val continueOutput = resources.getString(R.string.desktop_continue_output)
    val exitTmuxMode = resources.getString(R.string.desktop_exit_tmux_mode)
    val disconnected = resources.getString(R.string.desktop_disconnected)
    val savedHost = resources.getString(R.string.desktop_saved_host)
    val focusTile = resources.getString(R.string.desktop_focus_tile)
    private val fullRate = resources.getString(R.string.desktop_full_rate)
    val hostKeyMismatch = resources.getString(R.string.desktop_host_key_mismatch)
    val openHostKeySettings = resources.getString(R.string.desktop_open_host_key_settings)
    val unnamedWindowGone = resources.getString(R.string.desktop_unnamed_window_gone)
    val live = resources.getString(R.string.desktop_live)
    val bottom = resources.getString(R.string.desktop_bottom)
    val hideOverlay = resources.getString(R.string.desktop_hide_overlay)
    val show = resources.getString(R.string.desktop_show)
    val offline = resources.getString(R.string.desktop_offline)
    val liveTerminal = resources.getString(R.string.desktop_live_terminal)
    val loadingWorkspace = resources.getString(R.string.desktop_loading_workspace)
    val matchClientSize = resources.getString(R.string.desktop_match_client_size)
    val nextTile = resources.getString(R.string.desktop_next_tile)
    val openWorkspaceMenu = resources.getString(R.string.desktop_open_workspace_menu)
    val pane = resources.getString(R.string.desktop_pane)
    val paneDividerHandles = resources.getString(R.string.desktop_pane_divider_handles)
    val paneRearrangementSurface = resources.getString(R.string.desktop_pane_rearrangement_surface)
    val previousTile = resources.getString(R.string.desktop_previous_tile)
    val pullUpForKeyboard = resources.getString(R.string.desktop_pull_up_for_keyboard)
    val reconnectMenu = resources.getString(R.string.desktop_reconnect_menu)
    val reconnectStatus = resources.getString(R.string.desktop_reconnect_status)
    val reconnecting = resources.getString(R.string.desktop_reconnecting)
    val reconnectingTerminal = resources.getString(R.string.desktop_reconnecting_terminal)
    val refreshingLabel = resources.getString(R.string.desktop_refreshing)
    val refreshingTerminal = resources.getString(R.string.desktop_refreshing_terminal)
    val releaseToShowKeyboard = resources.getString(R.string.desktop_release_to_show_keyboard)
    val resume = resources.getString(R.string.desktop_resume)
    val retry = resources.getString(UiR.string.retry)
    val retryNow = resources.getString(R.string.desktop_retry_now)
    val retryReconnect = resources.getString(R.string.desktop_retry_reconnect)
    val retrySizing = resources.getString(R.string.desktop_retry_sizing)
    val revokedHostKey = resources.getString(R.string.desktop_revoked_host_key)
    val sessionGone = resources.getString(R.string.desktop_session_gone)
    val showKeyboard = resources.getString(R.string.desktop_show_keyboard)
    val signIn = resources.getString(R.string.desktop_sign_in)
    val sizingPending = resources.getString(R.string.desktop_sizing)
    val staleTerminalSnapshot = resources.getString(R.string.desktop_stale_terminal_snapshot)
    val tailscaleSignInNeeded = resources.getString(R.string.desktop_tailscale_sign_in_needed)
    val terminalClosed = resources.getString(R.string.desktop_terminal_closed)
    val terminalGrid = resources.getString(R.string.desktop_terminal_grid)
    val terminalUnavailable = resources.getString(R.string.desktop_terminal_unavailable)
    val throttled = resources.getString(R.string.desktop_throttled)
    val backgroundTerminal = resources.getString(R.string.desktop_background_terminal)
    val remoteClientExited = resources.getString(R.string.desktop_remote_client_exited)
    val changedKeyWarning = resources.getString(R.string.desktop_changed_key_warning)
    val sshLost = resources.getString(R.string.desktop_ssh_lost)
    val clientDetached = resources.getString(R.string.desktop_client_detached)
    val emptyDesktopAddTile = resources.getString(R.string.desktop_empty_desktop_add_tile)
    val revokedKeyWarning = resources.getString(R.string.desktop_revoked_key_warning)
    val tmuxSessionEnded = resources.getString(R.string.desktop_tmux_session_ended)
    val emptyDesktopOpenDrawer = resources.getString(R.string.desktop_empty_desktop_open_drawer)
    val updatingPanes = resources.getString(R.string.desktop_updating_panes)
    val verifyingHost = resources.getString(R.string.desktop_verifying_host)
    val virtualDesktop = resources.getString(R.string.desktop_virtual_desktop)
    val waitingForANetwork = resources.getString(R.string.desktop_waiting_for_a_network)
    val windowGone = resources.getString(R.string.desktop_window_gone)
    val workspaceUnavailable = resources.getString(R.string.desktop_workspace_unavailable)
    val notificationsOff = resources.getString(UiR.string.notifications_off)
    val lineActions = LineAction.entries.associateWith { resources.getString(it.labelId) }

    private val rates = mutableMapOf<Int, String>()
    private val tmuxModeNotices = mutableMapOf<Int, String>()
    private val histories =
        object : LruCache<Int, String>(32) {
            override fun create(key: Int): String =
                resources.getQuantityString(R.plurals.desktop_history, key, key)
        }
    private val clipped = mutableMapOf<ClippedRegion, String>()

    fun frameRate(fps: Int?): String =
        fps?.let {
            rates.getOrPut(it) { resources.getString(R.string.desktop_limited_rate, it) }
        } ?: fullRate

    fun reconnectingCompact(status: String): String =
        resources.getString(R.string.desktop_reconnecting_compact, status)

    fun history(lines: Int): String = histories.get(lines)

    fun tmuxModeNotice(mode: String?): String {
        val nameRes = tmuxModeNameRes(mode)
        return tmuxModeNotices.getOrPut(nameRes) {
            resources.getString(R.string.desktop_tmux_mode_notice, resources.getString(nameRes))
        }
    }

    fun describe(region: ClippedRegion): String =
        clipped.getOrPut(region) {
            resources.getString(
                if (region.offscreen) R.string.desktop_offscreen_edges
                else R.string.desktop_clipped_edges,
                region.edges.joinToString { resources.getString(it.labelId) },
            )
        }
}

/** Human-readable name for tmux's `pane_mode`, falling back to generic `tmux mode`. */
internal fun Resources.tmuxModeName(mode: String?): String = getString(tmuxModeNameRes(mode))

private fun tmuxModeNameRes(mode: String?): Int =
    when (mode) {
        "copy-mode" -> R.string.desktop_tmux_mode_copy
        "view-mode" -> R.string.desktop_tmux_mode_view
        "tree-mode" -> R.string.desktop_tmux_mode_tree
        "buffer-mode" -> R.string.desktop_tmux_mode_buffer
        "client-mode" -> R.string.desktop_tmux_mode_client
        "clock-mode" -> R.string.desktop_tmux_mode_clock
        "options-mode" -> R.string.desktop_tmux_mode_options
        else -> R.string.desktop_tmux_mode_generic
    }
