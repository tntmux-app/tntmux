package com.tntmux.core.tmux

import com.tntmux.core.connections.CreatedWindow
import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.SessionTrustHardFail
import com.tntmux.core.connections.SessionTrustRequired
import com.tntmux.core.connections.TerminalWindow
import com.tntmux.core.connections.TmuxClientService
import com.tntmux.core.connections.TmuxClientSize
import com.tntmux.core.connections.TmuxTargetService
import com.tntmux.core.connections.UnusableHostSettings
import com.tntmux.core.connections.WindowList
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.connections.credentialUnavailableMessage
import com.tntmux.core.connections.failureKind
import com.tntmux.core.connections.tmuxTooOldMessage
import com.tntmux.core.connections.toCore
import com.tntmux.core.connections.toCoreHostConfig
import com.tntmux.core.connections.userMessage
import com.tntmux.core.connections.windowLabels
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.text.isDisplaySafe
import com.tntmux.ffi.RejectionReason
import com.tntmux.ffi.SessionInfo
import com.tntmux.ffi.SessionWindows
import com.tntmux.ffi.TntmuxCore
import com.tntmux.ffi.TntmuxException
import java.time.DateTimeException
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_SESSION_NAME = 160

/**
 * Thin Android adapter around the generated binding. The process shares one lazily created core, so
 * connection pooling and host-key policy remain in Rust. Raw exception details are deliberately not
 * copied into UI errors.
 */
class FfiSessionService(
    coreFactory: () -> TntmuxCore,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val socketName: String = "",
) : SessionService, TmuxTargetService, TmuxClientService {
    private val core: TntmuxCore by lazy(LazyThreadSafetyMode.SYNCHRONIZED, coreFactory)

    override suspend fun listSessions(host: SavedHost): List<SessionSummary> =
        call(host) { config ->
            mapSessionWindows(
                core.listSessionWindows(config, socketName = socketName),
                host.address,
            )
        }

    override suspend fun newSession(host: SavedHost, name: String): CreatedWindow =
        call(host, creation = true) { config ->
            val created = core.newSession(config, socketName = socketName, name = name)
            val identity = created.identity.toTarget()
            CreatedWindow(
                SessionSummary(
                    created.sessionId,
                    safeSessionName(name, host.address),
                    1u,
                    0u,
                    formatCreatedTime(identity.sessionCreated),
                    identity,
                    name = safeSessionName(name, ""),
                ),
                WindowSummary(created.windowId, created.windowIndex, "", active = true),
            )
        }

    override suspend fun newWindow(
        host: SavedHost,
        session: SessionSummary,
        name: String,
    ): CreatedWindow {
        val expected = checkNotNull(session.identity) { "Refresh the session list first." }.toCore()
        return call(host, creation = true) { config ->
            val created =
                core.newWindow(
                    config,
                    socketName = socketName,
                    sessionId = session.id,
                    expected = expected,
                    name = name,
                )
            val safe = safeSessionName(name, "")
            CreatedWindow(
                session,
                WindowSummary(
                    created.windowId,
                    created.windowIndex,
                    safe,
                    active = false,
                    name = safe,
                ),
            )
        }
    }

    override suspend fun clientSizes(
        host: SavedHost,
        identity: SessionTargetIdentity,
    ): List<TmuxClientSize> =
        call(host, failure = { it.clientFailure(host) }) { config ->
            core
                .listClientSizes(config, socketName = socketName, expected = identity.toCore())
                .map {
                    TmuxClientSize(
                        safeSessionName(it.name, "tmux client"),
                        it.columns.coerceIn(2u, 512u).toInt(),
                        it.rows.coerceIn(2u, 256u).toInt(),
                    )
                }
        }

    private suspend fun <T> call(
        host: SavedHost,
        creation: Boolean = false,
        failure: (TntmuxException) -> SessionListFailure = {
            if (creation) it.creationFailure(host) else hostFailure(host, it.failureKind())
        },
        block: (com.tntmux.ffi.HostConfig) -> T,
    ): T {
        return withContext(dispatcher) {
            try {
                block(host.toCoreHostConfig())
            } catch (error: TntmuxException.HostKeyUnknown) {
                throw SessionTrustRequired(error.contact)
            } catch (error: TntmuxException.HostKeyMismatch) {
                throw SessionTrustHardFail(
                    error.host,
                    error.port,
                    error.algorithm,
                    error.expected,
                    error.got,
                    revoked = false,
                )
            } catch (error: TntmuxException.HostKeyRevoked) {
                throw SessionTrustHardFail(
                    error.host,
                    error.port,
                    error.algorithm,
                    emptyList(),
                    error.fingerprint,
                    revoked = true,
                )
            } catch (error: TntmuxException.CredentialUnavailable) {
                throw SessionListFailure(
                    error.failureKind(),
                    credentialUnavailableMessage(host, error.lost),
                )
            } catch (error: TntmuxException.TmuxTooOld) {
                throw SessionListFailure(
                    error.failureKind(),
                    tmuxTooOldMessage(error.found),
                )
            } catch (error: TntmuxException) {
                throw failure(error)
            } catch (error: UnusableHostSettings) {
                // A host that needs an edit, such as an SSH-key host without its key, says what it
                // needs.
                throw SessionListFailure(SessionFailureKind.AUTHENTICATION, error.message!!)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                throw SessionListFailure(SessionFailureKind.INTERNAL)
            }
        }
    }
}

/** Sessions in [mapSessions] order, each with its index-ordered named windows. */
fun mapSessionWindows(entries: Iterable<SessionWindows>, hostname: String): List<SessionSummary> {
    val listed = entries.toList()
    val windows = listed.associate { it.session.id to it.windows }
    return mapSessions(listed.map { it.session }, hostname).map { session ->
        val ordered = windows.getValue(session.id).sortedBy { it.index }
        val labels =
            windowLabels(
                ordered.map {
                    TerminalWindow(it.id, safeSessionName(it.name, ""))
                },
                hostname,
            )
        session.copy(
            windowList =
                WindowList(
                    ordered.map {
                        WindowSummary(
                            it.id,
                            it.index,
                            labels.getValue(it.id),
                            it.active,
                            safeSessionName(it.name, ""),
                        )
                    },
                ),
        )
    }
}

private fun com.tntmux.ffi.SessionIdentity.toTarget() =
    SessionTargetIdentity(serverPid, serverStarted, sessionCreated)

fun mapSessions(sessions: Iterable<SessionInfo>, hostname: String = "Host"): List<SessionSummary> {
    val entries = sessions.toList()
    val titles =
        windowLabels(
            entries.map {
                TerminalWindow(it.id, safeSessionName(it.name, hostname))
            },
            hostname,
        )
    return entries
        .map { session ->
            SessionSummary(
                id = session.id,
                displayName = titles.getValue(session.id),
                windows = session.windows,
                attached = session.attached,
                createdAt = formatCreatedTime(session.created),
                identity = session.identity.toTarget(),
                name = safeSessionName(session.name, ""),
            )
        }
        .sortedWith(
            compareBy(String.CASE_INSENSITIVE_ORDER, SessionSummary::displayName)
                .thenBy(SessionSummary::id),
        )
}

fun safeSessionName(
    name: String,
    hostname: String,
): String {
    val normalized = name.trim()
    return if (
        name.length <= MAX_SESSION_NAME &&
            name.isDisplaySafe() &&
            normalized.isNotEmpty() &&
            normalized.length <= MAX_SESSION_NAME
    ) {
        normalized
    } else {
        hostname
    }
}

internal fun formatCreatedTime(epochSeconds: ULong): String? {
    if (epochSeconds > Long.MAX_VALUE.toULong()) return null
    return try {
        DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochSecond(epochSeconds.toLong()))
    } catch (_: DateTimeException) {
        null
    }
}

/** Matching a size reads the tile's own server: a replaced one needs the tile reconnected. */
private fun TntmuxException.clientFailure(host: SavedHost): SessionListFailure =
    when (this) {
        is TntmuxException.TargetChanged ->
            SessionListFailure(
                SessionFailureKind.PROTOCOL,
                "This tile's tmux server changed. Reconnect it first.",
            )
        else -> hostFailure(host, failureKind())
    }

/** Creation is not listing: say what happened to the target, never that a response was invalid. */
private fun TntmuxException.creationFailure(host: SavedHost): SessionListFailure =
    when (this) {
        is TntmuxException.TargetChanged ->
            SessionListFailure(
                SessionFailureKind.PROTOCOL,
                "The tmux server or session changed. Refresh and try again.",
            )
        is TntmuxException.SessionNotFound ->
            SessionListFailure(
                SessionFailureKind.PROTOCOL,
                "That tmux session no longer exists. Refresh and try again.",
            )
        is TntmuxException.InvalidArgument ->
            SessionListFailure(SessionFailureKind.PROTOCOL, "Choose a valid tmux name.")
        is TntmuxException.Rejected ->
            SessionListFailure(
                SessionFailureKind.PROTOCOL,
                if (reason == RejectionReason.REPLACEMENT_WINDOW_NOT_REMOVED) {
                    "The tmux target changed, and the window created in its replacement could not be removed."
                } else {
                    "tmux did not create it as asked. Refresh and check before trying again."
                },
            )
        is TntmuxException.Protocol ->
            SessionListFailure(
                SessionFailureKind.PROTOCOL,
                "tmux did not confirm creation. Refresh before trying again.",
            )
        is TntmuxException.Closed ->
            SessionListFailure(
                SessionFailureKind.CLOSED,
                "The SSH connection closed before tmux confirmed it. Refresh before trying again.",
            )
        // The command may have run before the connection dropped: never invite a blind retry.
        is TntmuxException.RetryableTransport,
        is TntmuxException.Timeout,
        is TntmuxException.Internal ->
            SessionListFailure(
                failureKind(),
                "The connection was interrupted; tmux may have created it. Refresh before trying again.",
            )
        else -> hostFailure(host, failureKind())
    }

/**
 * A failure of [kind] on [host]: one that couldn't reach a Tailscale SSH host says what this phone
 * needs.
 */
private fun hostFailure(host: SavedHost, kind: SessionFailureKind): SessionListFailure =
    if (kind == SessionFailureKind.CONNECTION)
        SessionListFailure(kind, com.tntmux.core.connections.tailnetReach(host, kind.userMessage()))
    else SessionListFailure(kind)
