package com.tntmux.core.connections

import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SessionTargetIdentity

data class SessionSummary(
    val id: ULong,
    val displayName: String,
    val windows: UInt,
    val attached: UInt,
    /** ISO-8601 UTC timestamp, or null when tmux supplies an unrepresentable time. */
    val createdAt: String?,
    val identity: SessionTargetIdentity? = null,
    /** Windows listed with this session in the same server generation. */
    val windowList: WindowList = WindowList(),
    /** The tmux name when display-safe, else empty; [displayName] may be a fallback label. */
    val name: String = "",
)

/**
 * A listed tmux window; ids are routing keys, [displayName] is the label, [name] the safe tmux name
 * or empty.
 */
data class WindowSummary(
    val id: ULong,
    val index: UInt,
    val displayName: String,
    val active: Boolean,
    val name: String = "",
)

/**
 * A session's listed windows: a private copy with List equality. The marker keeps [SessionSummary]
 * Compose-stable (a bare List is not), so unchanged session rows still skip.
 */
@androidx.compose.runtime.Immutable
class WindowList(windows: List<WindowSummary> = emptyList()) : AbstractList<WindowSummary>() {
    private val windows = windows.toList()
    override val size: Int
        get() = windows.size

    override fun get(index: Int): WindowSummary = windows[index]
}

/** An explicitly created window and the listed session generation that owns it. */
data class CreatedWindow(val session: SessionSummary, val window: WindowSummary)

fun interface SessionService {
    suspend fun listSessions(host: SavedHost): List<SessionSummary>
}

/** Another attached tmux client's usable window area, for matching a tile to it. */
data class TmuxClientSize(val name: String, val columns: Int, val rows: Int)

/**
 * The other clients on a tile's tmux server, most recently active first; explicit requests only.
 */
fun interface TmuxClientService {
    suspend fun clientSizes(host: SavedHost, identity: SessionTargetIdentity): List<TmuxClientSize>
}

/** Explicit user creation only; recovery never creates replacement targets. */
interface TmuxTargetService {
    suspend fun newSession(host: SavedHost, name: String): CreatedWindow

    suspend fun newWindow(host: SavedHost, session: SessionSummary, name: String): CreatedWindow
}
