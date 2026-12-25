package com.tntmux.core.workspace

import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.text.isDisplaySafe
import com.tntmux.ffi.InvalidArgumentReason
import com.tntmux.ffi.RejectionReason
import com.tntmux.ffi.TntmuxException
import kotlinx.coroutines.CancellationException

/**
 * What a tile menu renames or kills (`docs/behavior/storage-and-hosts.md#renames-and-kills`): its
 * tmux window, focused pane, or session.
 */
/** [session]: whether it edits the tile's session rather than its window or pane. */
enum class TmuxManageKind(val session: Boolean = false) {
    RENAME_WINDOW,
    RENAME_SESSION(session = true),
    KILL_PANE,
    KILL_WINDOW,
    KILL_SESSION(session = true),
}

/**
 * A tile menu's [kind] for [tileId], as its tile showed when asked: its window [windowId] and
 * focused pane [paneId] (none while not live) and [target], tmux's name for the window or session.
 * The edit goes to those, never to whatever shows by the time it is confirmed.
 */
class TmuxManage(
    val tileId: String,
    val kind: TmuxManageKind,
    val target: String,
    val windowId: ULong?,
    val paneId: ULong?,
)

private const val MAX_TMUX_NAME = 160

/** The tile menu's [kind] for [tileId] as its [controller] shows it now. */
fun tmuxManage(tileId: String, kind: TmuxManageKind, controller: TerminalController?): TmuxManage {
    val live = controller?.state?.value as? TerminalUiState.Live
    val frame = controller?.frame?.value
    val target =
        if (kind == TmuxManageKind.RENAME_SESSION || kind == TmuxManageKind.KILL_SESSION)
            live?.sessionName.orEmpty()
        else controller?.windows?.value?.firstOrNull { it.id == frame?.id }?.name.orEmpty()
    return TmuxManage(tileId, kind, target, frame?.id, live?.paneId)
}

/**
 * Why tmux wouldn't take [name] as a window's (or a [session]'s) name as given, as the core checks
 * it; null if it would.
 */
fun tmuxNameProblem(name: String, session: Boolean): String? =
    when {
        name.trim() != name -> "No spaces at the start or end."
        name.codePointCount(0, name.length) > MAX_TMUX_NAME -> "At most $MAX_TMUX_NAME characters."
        name.any(Char::isISOControl) -> "No control characters."
        name.endsWith(';') -> "It can't end with ;"
        session && name.isEmpty() -> "Enter a name."
        session && (':' in name || '.' in name) -> "A session name can't hold : or ."
        else -> null
    }

/**
 * The tiles showing [tileId]'s tmux session (its host, server and session), which go when it is
 * killed.
 */
fun SavedCollection.sessionTileIds(tileId: String): Set<String> {
    val source = tiles.firstOrNull { it.id == tileId } ?: return emptySet()
    return tiles
        .filter {
            it.sessionId == source.sessionId &&
                it.identity == source.identity &&
                it.hostId == source.hostId &&
                it.hostFingerprint == source.hostFingerprint
        }
        .map { it.id }
        .toSet()
}

/** [kind]'s tmux edit of [window], its [pane] or its session; [name] for a rename. */
internal fun tmuxEdit(kind: TmuxManageKind, name: String, window: ULong, pane: ULong): TmuxEdit =
    when (kind) {
        TmuxManageKind.RENAME_WINDOW -> TmuxEdit.RenameWindow(window, name)
        TmuxManageKind.RENAME_SESSION -> TmuxEdit.RenameSession(name)
        TmuxManageKind.KILL_PANE -> TmuxEdit.KillPane(pane)
        TmuxManageKind.KILL_WINDOW -> TmuxEdit.KillWindow(window)
        TmuxManageKind.KILL_SESSION -> TmuxEdit.KillSession
    }

/** UI copy for an edit that failed. A timed-out command may have already run. */
fun tmuxEditFailure(error: Exception): String =
    when (error) {
        is TntmuxException.TargetChanged -> "The tmux target changed. Choose a session again."
        is TntmuxException.WindowGone,
        is TntmuxException.PaneGone -> "That window or pane is gone."
        is TntmuxException.Closed,
        is TntmuxException.RetryableTransport,
        is TntmuxException.Timeout ->
            "tmux did not confirm the change. Refresh and check before trying again."
        is TntmuxException.Busy -> "A tmux operation is already pending."
        is TntmuxException.InvalidArgument ->
            when (error.reason) {
                InvalidArgumentReason.INVALID_NAME -> "Choose a valid tmux name."
                InvalidArgumentReason.INVALID_GRID ->
                    "The window size must be at least two cells in each direction."
                InvalidArgumentReason.INVALID_PANE_SELECTION ->
                    "Choose a valid pane in this window."
                InvalidArgumentReason.INVALID_DISPLACEMENT -> "Choose a valid divider displacement."
                InvalidArgumentReason.INPUT_TOO_LARGE,
                InvalidArgumentReason.INVALID_PUBLIC_KEY -> "Check the requested tmux change."
            }
        is TntmuxException.Rejected ->
            when (error.reason) {
                RejectionReason.LAYOUT_CHANGED -> "The pane layout changed. Refresh and try again."
                RejectionReason.LAYOUT_UNAVAILABLE -> "The window has no layout yet."
                RejectionReason.UNZOOM_REQUIRED ->
                    "Unzoom the tmux window before rearranging panes."
                RejectionReason.DIVIDER_GONE -> "This divider no longer exists."
                RejectionReason.DIVIDER_NOT_RESIZABLE -> "This divider cannot be resized."
                RejectionReason.DIVIDER_AT_LIMIT -> "This divider is at its minimum-size limit."
                RejectionReason.SCROLLBARS_ENABLED ->
                    "Pane resizing requires tmux pane-scrollbars off."
                RejectionReason.NOT_WINDOW_OWNER -> "Show this tile first."
                RejectionReason.GRID_NOT_APPLIED -> "tmux did not apply the requested window size."
                RejectionReason.OUTPUT_SELECTION_CHANGED ->
                    "The selected window changed. Try again."
                RejectionReason.REPLACEMENT_WINDOW_NOT_REMOVED ->
                    "The tmux target changed, and the window created in its replacement could not be removed."
                RejectionReason.COMMAND_REJECTED,
                RejectionReason.VISIBILITY_REJECTED ->
                    error.detail
                        ?.lineSequence()
                        ?.map(String::trim)
                        ?.filter(String::isNotEmpty)
                        ?.joinToString(" ")
                        ?.takeIf { it.isNotBlank() && it.isDisplaySafe() }
                        ?: "tmux didn't take the change."
            }
        is TntmuxException -> "tmux didn't take the change."
        else -> error.message?.takeIf { it.isNotBlank() } ?: "tmux didn't take it."
    }

/**
 * [manage] (a rename to [name], or one of [TmuxManageKind]'s kills) of the window and pane its tile
 * showed when asked, on the tile's live connection: null once tmux has taken it, else why not.
 */
suspend fun TerminalController.manage(manage: TmuxManage, name: String): String? {
    val window = manage.windowId
    val pane = manage.paneId
    val connection = liveConnection
    if (
        window == null || pane == null || connection == null || state.value !is TerminalUiState.Live
    )
        return "Connect this tile first."
    // A hidden tile's window is sized, and so edited, by tmux's other clients until it shows (the
    // core refuses its edits).
    if (!manage.kind.session && outputSuspended.value) return "Show this tile first."
    return try {
        connection.edit(tmuxEdit(manage.kind, name, window, pane))
        null
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        tmuxEditFailure(error)
    }
}
