package com.tntmux.core.workspace

import com.tntmux.core.connections.CreatedWindow
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.TmuxTargetService
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/*
 * The reconnect sheet: what a tile can show on its host now, after a reboot, a killed or re-created session or a
 * closed window, and what one tap would do. Every choice is the user's: nothing here attaches to a reused id or
 * creates a target by itself.
 */

/**
 * A tile's names as it last showed them: its session's and its window's (null or blank when
 * unknown).
 */
data class TileWas(val session: String?, val window: String?)

/** What the sheet's one-tap suggestion does. */
sealed interface ReconnectSuggestion {
    /**
     * The tile's own window still runs, maybe moved to another session: its tile opens it again, as
     * saved now.
     */
    data class Reattach(val session: SessionSummary, val window: WindowSummary) :
        ReconnectSuggestion

    /**
     * The window with the tile's session and window names, which is now in another session or
     * server.
     */
    data class Window(val session: SessionSummary, val window: WindowSummary) : ReconnectSuggestion

    /**
     * The tile's session name runs, without a window of its window's name: a new one of that name
     * there.
     */
    data class NewWindow(val session: SessionSummary, val name: String) : ReconnectSuggestion

    /** No session of the tile's session name runs (after a reboot, none at all): start one. */
    data class NewSession(val name: String) : ReconnectSuggestion
}

/**
 * A listed window: [tiledBy], another tile already showing it (so it can't be chosen); [here] when
 * it is this tile's own.
 */
data class ReconnectWindow(val window: WindowSummary, val tiledBy: String?, val here: Boolean)

/** A listed session and its windows. */
data class ReconnectSession(val session: SessionSummary, val windows: List<ReconnectWindow>)

/** A gone tile and the window its names match. */
data class ReconnectMatch(
    val tileId: String,
    val session: SessionSummary,
    val window: WindowSummary,
)

/**
 * What the sheet offers: its [suggestion]; [all], every gone tile of the host with a match by name
 * when there are two or more of them, this one among them; the host's [sessions]; a
 * [newSessionName] that is free; and whether the tile is [live] on its own window, which it then
 * needn't choose.
 */
data class ReconnectChoices(
    val suggestion: ReconnectSuggestion?,
    val all: List<ReconnectMatch>,
    val sessions: List<ReconnectSession>,
    val newSessionName: String,
    val live: Boolean = false,
)

/**
 * The choices for tile [tileId] of [saved] among its host's listed [sessions]. [live] while it
 * shows its own window, then nothing is suggested; [gone], the tiles whose target has gone; [was],
 * each tile's names. A window matches a tile by its session's and window's names exactly once, and
 * only while no other tile shows it.
 */
fun reconnectChoices(
    tileId: String,
    saved: SavedCollection,
    sessions: List<SessionSummary>,
    live: Boolean,
    gone: Set<String>,
    was: (String) -> TileWas,
): ReconnectChoices {
    val tile = saved.tiles.first { it.id == tileId }
    fun owner(session: SessionSummary, window: WindowSummary) =
        saved.tileFor(tile.hostId, session.identity!!, window.id)?.id
    // Only a listing with its generation can be opened.
    val listed =
        sessions
            .filter { it.identity != null }
            .map { session ->
                ReconnectSession(
                    session,
                    session.windowList.map { window ->
                        val shownBy = owner(session, window)
                        ReconnectWindow(
                            window,
                            shownBy.takeUnless { it == tileId },
                            shownBy == tileId,
                        )
                    },
                )
            }
    fun named(id: String): Pair<ReconnectSession, String?>? {
        val names = was(id)
        val session = names.session?.takeIf { it.isNotBlank() } ?: return null
        return listed
            .firstOrNull { it.session.name == session }
            ?.let { it to names.window?.takeIf(String::isNotBlank) }
    }
    fun match(id: String): ReconnectMatch? {
        val (session, window) = named(id) ?: return null
        val found = session.windows.singleOrNull { it.window.name == window }?.window ?: return null
        return ReconnectMatch(id, session.session, found).takeIf {
            owner(session.session, found).let { it == null || it == id }
        }
    }
    val names = was(tileId)
    fun suggest(): ReconnectSuggestion? {
        if (live) return null
        listed
            .firstNotNullOfOrNull { session ->
                session.windows.firstOrNull { it.here }?.let { session.session to it.window }
            }
            ?.let { (session, window) ->
                return ReconnectSuggestion.Reattach(session, window)
            }
        match(tileId)?.let {
            return ReconnectSuggestion.Window(it.session, it.window)
        }
        val sessionName = names.session?.takeIf(String::isNotBlank) ?: return null
        val (session, window) = named(tileId) ?: return ReconnectSuggestion.NewSession(sessionName)
        // A window of its name that another tile shows, or two of them, suggest nothing: the list
        // has them.
        if (window != null)
            return ReconnectSuggestion.NewWindow(session.session, window).takeIf {
                session.windows.none { it.window.name == window }
            }
        // Its window's name unknown (it showed its session's active window): that session's active
        // window now.
        return session.windows
            .firstOrNull { it.window.active && it.tiledBy == null }
            ?.let { ReconnectSuggestion.Window(session.session, it.window) }
    }
    val suggestion = suggest()
    // Each window once: two gone tiles of the same names match neither.
    val matches =
        saved.tiles
            .filter { it.hostId == tile.hostId && it.id in gone }
            .mapNotNull { match(it.id) }
            .groupBy { it.session.identity to it.window.id }
            .values
            .filter { it.size == 1 }
            .flatten()
    val all = if (matches.size >= 2 && matches.any { it.tileId == tileId }) matches else emptyList()
    val free = names.session?.takeIf { name -> listed.none { it.session.name == name } }.orEmpty()
    return ReconnectChoices(suggestion, all, listed, free, live)
}

/**
 * What the reconnect sheet reads of each tile, as the desktop last drew it: its [titles], the names
 * it [was] showing, what each [gone] one's target lost, and the [live] ones.
 */
data class ReconnectTiles(
    val titles: Map<String, String> = emptyMap(),
    private val was: Map<String, TileWas> = emptyMap(),
    val gone: Map<String, TargetLoss> = emptyMap(),
    val live: Set<String> = emptySet(),
) {
    /** The names tile [id] was showing: none for one the desktop hasn't drawn yet. */
    fun named(id: String): TileWas = was[id] ?: TileWas(null, null)
}

/**
 * What the sheet shows of its host's sessions: loading, listed, or why they could not be listed.
 */
sealed interface ReconnectListing {
    data object Loading : ReconnectListing

    data class Listed(val sessions: List<SessionSummary>) : ReconnectListing

    data class Failed(val message: String) : ReconnectListing
}

/**
 * The sheet's state: for which tile and host, its [listing], an action [pending], and the last
 * action's [error].
 */
data class ReconnectState(
    val tileId: String,
    val host: SavedHost,
    val listing: ReconnectListing = ReconnectListing.Loading,
    val pending: Boolean = false,
    val error: String? = null,
)

/**
 * What a choice in the sheet does to its tile: each rebinds it in place, its own window again
 * included.
 */
sealed interface ReconnectAction {
    data class Window(val tileId: String, val session: SessionSummary, val window: WindowSummary) :
        ReconnectAction

    data class NewWindow(val tileId: String, val session: SessionSummary, val name: String) :
        ReconnectAction

    data class NewSession(val tileId: String, val name: String) : ReconnectAction

    data class All(val matches: List<ReconnectMatch>) : ReconnectAction
}

/**
 * The reconnect sheet's work: listing a tile's host's sessions, then pointing the tile at what the
 * user chose, one action at a time across every tile. A tile keeps its place, label, and text size
 * (WorkspaceCommands.open's reselection). A failure stays in [state] until the next action; success
 * closes the sheet ([state] null). Main thread.
 */
class TileReconnector(
    private val collection: WorkspaceCommands,
    private val sessions: SessionService,
    private val targets: TmuxTargetService,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow<ReconnectState?>(null)
    val state: StateFlow<ReconnectState?> = mutableState
    private var listing: Job? = null
    private var choosing: Job? = null

    /**
     * Opens the sheet for [tileId] on [host] (its host as saved now) and lists its sessions;
     * nothing acts while a choice runs.
     */
    fun open(tileId: String, host: SavedHost) {
        mutableState.value = ReconnectState(tileId, host, pending = choosing?.isActive == true)
        refresh()
    }

    /** Lists the host's sessions again (Try again). */
    fun refresh() {
        val shown = mutableState.value ?: return
        listing?.cancel()
        mutableState.value = shown.copy(listing = ReconnectListing.Loading, error = null)
        listing = scope.launch {
            val listed: ReconnectListing = attempt {
                sessions.listSessions(shown.host)
            }
                .fold(
                    { ReconnectListing.Listed(it) },
                    { ReconnectListing.Failed(listingMessage(it)) },
                )
            // Closing the sheet, or opening it again, cancelled this listing first.
            mutableState.value = mutableState.value!!.copy(listing = listed)
        }
    }

    /** Closes the sheet; an action under way finishes, its result unseen. */
    fun close() {
        listing?.cancel()
        mutableState.value = null
    }

    /**
     * Runs [action]; nothing while another runs. Success closes the sheet; a failure says why in
     * it.
     */
    fun choose(action: ReconnectAction) {
        val shown = mutableState.value?.takeUnless { it.pending } ?: return
        mutableState.value = shown.copy(pending = true, error = null)
        choosing = scope.launch {
            val failed = attempt { run(shown.host, action) }.exceptionOrNull()
            val now = mutableState.value ?: return@launch
            mutableState.value =
                when {
                    // Opened for another tile meanwhile: its result goes unseen, and that sheet can
                    // act again.
                    now.tileId != shown.tileId -> now.copy(pending = false)
                    else ->
                        failed?.let {
                            now.copy(
                                pending = false,
                                error = it.message ?: "The tile could not be reconnected.",
                            )
                        }
                }
        }
    }

    private suspend fun run(host: SavedHost, action: ReconnectAction) {
        when (action) {
            // Its own window again too: rebinding follows a moved window and the host as saved now,
            // which a retry doesn't.
            is ReconnectAction.Window -> open(host, action.session, action.window, action.tileId)
            is ReconnectAction.NewWindow ->
                created(action.tileId, host) { it.newWindow(host, action.session, action.name) }
            is ReconnectAction.NewSession ->
                created(action.tileId, host) { it.newSession(host, action.name) }
            // In turn, stopping at the first that fails: those before it stay reconnected.
            is ReconnectAction.All ->
                action.matches.forEachIndexed { done, match ->
                    attempt { open(host, match.session, match.window, match.tileId) }
                        .onFailure { error ->
                            throw IllegalStateException(
                                listOfNotNull(
                                        "$done of ${action.matches.size} reconnected.",
                                        error.message,
                                    )
                                    .joinToString(" "),
                                error,
                            )
                        }
                }
        }
    }

    private suspend fun created(
        tileId: String,
        host: SavedHost,
        create: suspend (TmuxTargetService) -> CreatedWindow,
    ) {
        // Nothing made for a tile closed meanwhile.
        check(collection.state.value.saved!!.tiles.any { it.id == tileId }) { TILE_CLOSED }
        val made = create(targets)
        open(host, made.session, made.window, tileId)
    }

    private suspend fun open(
        host: SavedHost,
        session: SessionSummary,
        window: WindowSummary,
        tileId: String,
    ) {
        // A refused command publishes its reason.
        if (
            !collection
                .open(host, session, window.id, replaceTileId = tileId, windowName = window.name)
                .await()
        ) {
            throw IllegalStateException(collection.state.value.error)
        }
    }
}

/** What [block] returned, or how it failed; cancellation still cancels. */
private suspend fun <T> attempt(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Result.failure(error)
    }

const val TILE_CLOSED = "That tile was closed."

/** Why a host's sessions could not be listed, in the user's words. */
private fun listingMessage(error: Throwable): String =
    when (error) {
        is SessionListFailure -> error.message!!
        is com.tntmux.core.connections.SessionTrustRequired,
        is com.tntmux.core.connections.SessionTrustHardFail ->
            "This host's key must be checked first: choose Another host…, then this host."
        else -> "The sessions could not be listed."
    }
