package com.tntmux.core.tmux

import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.SessionTrustHardFail
import com.tntmux.core.connections.SessionTrustRequired
import com.tntmux.core.connections.TmuxClientSize
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.connections.failureKind
import com.tntmux.core.connections.tmuxTooOldMessage
import com.tntmux.core.connections.toCore
import com.tntmux.core.connections.userMessage
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.testing.ListingFakeCore
import com.tntmux.core.testing.SessionListingFixtures
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.ffi.BusyReason
import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.InvalidArgumentReason
import com.tntmux.ffi.RejectionReason
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.SessionIdentity
import com.tntmux.ffi.SessionInfo
import com.tntmux.ffi.SessionWindows
import com.tntmux.ffi.TimeoutOperation
import com.tntmux.ffi.TntmuxException
import com.tntmux.ffi.WindowInfo
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Test

class FfiSessionServiceTest : SessionListingFixtures() {

    @Test
    fun passwordSessionRequestsUseExactCredentialsAndCancellationIsNotAnError(): Unit =
        runBlocking {
            val core = ListingFakeCore()
            val service = FfiSessionService({ core }, Dispatchers.Unconfined, "custom-socket")
            val passwordHost = savedHost().copy(authFlavor = AuthFlavor.PASSWORD)
            assertEquals(
                "alpha",
                service.listSessions(passwordHost).single().displayName,
                "password listing",
            )
            assertEquals("custom-socket", core.lastSocket, "named socket forwarding")
            assertEquals(
                passwordHost.id,
                core.lastHost?.passwordId,
                "the core fetches the saved password by the host's id",
            )
            service.listSessions(savedHost().copy(id = "agent-host"))
            assertEquals(null, core.lastHost?.passwordId, "agent auth names no password")

            // A saved password the core couldn't read says so, and how to recover.
            for ((lost, words) in listOf(true to "Edit the host", false to "Try again")) {
                core.failure =
                    TntmuxException.CredentialUnavailable(
                        lost,
                        if (lost) RetryClass.NEEDS_USER else RetryClass.TRANSIENT,
                    )
                val failed =
                    expectSuspendThrows<SessionListFailure> { service.listSessions(passwordHost) }
                assertEquals(
                    SessionFailureKind.AUTHENTICATION,
                    failed.kind,
                    "credential failure kind",
                )
                val message = failed.message.orEmpty()
                assertTrue(message.contains(words), message)
            }
            // An SSH-key host's is its key, and the core asks for that key by id.
            val keyHost =
                savedHost().copy(authFlavor = AuthFlavor.SSH_KEY, keyId = "key-0123456789abcdef")
            core.failure = null
            service.listSessions(keyHost)
            assertEquals("key-0123456789abcdef", core.lastHost?.keyId, "the host's key")
            for ((lost, message) in
                listOf(
                    true to com.tntmux.core.connections.SAVED_KEY_LOST,
                    false to com.tntmux.core.connections.SAVED_KEY_BUSY,
                )) {
                core.failure =
                    TntmuxException.CredentialUnavailable(
                        lost,
                        if (lost) RetryClass.NEEDS_USER else RetryClass.TRANSIENT,
                    )
                assertEquals(
                    message,
                    expectSuspendThrows<SessionListFailure> { service.listSessions(keyHost) }
                        .message,
                    "key failure",
                )
            }
            core.failure = null
            // One without its key (as an identity-file host now reads) says what it needs, without
            // reaching the core.
            val keyless =
                expectSuspendThrows<SessionListFailure> {
                    service.listSessions(keyHost.copy(keyId = null))
                }
            assertEquals(
                SessionFailureKind.AUTHENTICATION to "Choose an SSH key for this host",
                keyless.kind to keyless.message,
                "keyless",
            )
            assertEquals("key-0123456789abcdef", core.lastHost?.keyId, "the core wasn't asked")

            val cancellation = CancellationException("cancel listing")
            core.failure = cancellation
            val observed =
                expectSuspendThrows<CancellationException> { service.listSessions(passwordHost) }
            assertTrue(
                observed === cancellation,
                "cancellation must propagate, not become UI failure",
            )
            core.failure = null
            assertEquals(
                "alpha",
                service.listSessions(passwordHost).single().displayName,
                "recovery after cancel",
            )
        }

    @Test
    fun sessionMappingSanitizesSortsAndHandlesNumericBounds() {
        val unnamed = listOf(info(814u, ""), info(916u, " "), info(912u, "Host (1)"))
        val fallback = mapSessions(unnamed)
        assertEquals(
            mapOf(814uL to "Host (2)", 916uL to "Host (3)", 912uL to "Host (1)"),
            fallback.associate { it.id to it.displayName },
            "without endpoint context use readable, unambiguous host labels",
        )
        assertEquals(
            fallback,
            mapSessions(unnamed.reversed()),
            "fallback names cannot depend on server listing order",
        )
        val mapped =
            mapSessions(
                listOf(
                    info(
                        9u,
                        "zeta",
                        windows = UInt.MAX_VALUE,
                        attached = UInt.MAX_VALUE,
                        created = ULong.MAX_VALUE,
                    ),
                    info(2u, " Alpha ", windows = 1u, attached = 1u, created = 0u),
                    info(3u, "safe\u202eevil", windows = 2u, attached = 0u, created = 1u),
                    info(4u, "", windows = 0u, attached = 2u, created = Long.MAX_VALUE.toULong()),
                    info(1u, "alpha", windows = 3u, attached = 0u, created = 2u),
                    info(5u, "x".repeat(161), windows = 1u, attached = 0u, created = 3u),
                    info(6u, "\talpha", windows = 1u, attached = 0u, created = 4u),
                    info(7u, "alpha\n", windows = 1u, attached = 0u, created = 5u),
                    info(8u, " ".repeat(161) + "alpha", windows = 1u, attached = 0u, created = 6u),
                ),
                hostname = "remote.tail",
            )

        assertEquals(
            listOf(1uL, 2uL, 3uL, 4uL, 5uL, 6uL, 7uL, 8uL, 9uL),
            mapped.map(SessionSummary::id),
            "case-insensitive name ordering with id tie-break",
        )
        assertEquals("Alpha", mapped.single { it.id == 2uL }.displayName, "safe name trim")
        assertEquals(
            com.tntmux.ffi.SessionIdentity(123u, 1u, 0u),
            mapped.single { it.id == 2uL }.identity!!.toCore(),
            "checked identity survives UI mapping",
        )
        assertEquals(
            "remote.tail (1)",
            mapped.single { it.id == 3uL }.displayName,
            "bidi name fallback",
        )
        assertEquals(
            "remote.tail (2)",
            mapped.single { it.id == 4uL }.displayName,
            "blank name fallback",
        )
        assertEquals(
            "remote.tail (3)",
            mapped.single { it.id == 5uL }.displayName,
            "long name fallback",
        )
        assertEquals(
            "remote.tail (4)",
            mapped.single { it.id == 6uL }.displayName,
            "leading control fallback",
        )
        assertEquals(
            "remote.tail (5)",
            mapped.single { it.id == 7uL }.displayName,
            "trailing control fallback",
        )
        assertEquals(
            "remote.tail (6)",
            mapped.single { it.id == 8uL }.displayName,
            "padded long fallback",
        )
        assertEquals(1u, mapped.single { it.id == 2uL }.windows, "single window")
        assertEquals(0u, mapped.single { it.id == 4uL }.windows, "zero windows")
        assertEquals(1u, mapped.single { it.id == 2uL }.attached, "one attached client")
        assertEquals(0u, mapped.single { it.id == 3uL }.attached, "detached session")
        assertEquals(
            UInt.MAX_VALUE,
            mapped.single { it.id == 9uL }.attached,
            "client count upper bound",
        )
        assertEquals("1970-01-01T00:00:00Z", formatCreatedTime(0u), "epoch rendering")
        assertEquals(
            null,
            formatCreatedTime(ULong.MAX_VALUE),
            "ulong time bound",
        )
        assertEquals(
            null,
            formatCreatedTime(Long.MAX_VALUE.toULong()),
            "Instant range bound",
        )
    }

    @Test
    fun sessionWindowsKeepListingOrderReadableNamesAndCreationForwardsExactTargets(): Unit =
        runBlocking {
            val identity = SessionIdentity(123u, 1u, 0u)
            val listed =
                mapSessionWindows(
                    listOf(
                        SessionWindows(
                            SessionInfo(2u, "zeta", 2u, 0u, 0u, identity),
                            listOf(
                                WindowInfo(9u, 4u, "logs", false),
                                WindowInfo(8u, 1u, "", true),
                                WindowInfo(7u, 2u, "bad\u202e", false),
                            ),
                        ),
                        SessionWindows(SessionInfo(1u, "alpha", 0u, 1u, 0u, identity), emptyList()),
                    ),
                    hostname = "remote.tail",
                )
            assertEquals(
                listOf(1uL, 2uL),
                listed.map { it.id },
                "sessions keep mapSessions ordering",
            )
            assertEquals(emptyList<WindowSummary>(), listed[0].windowList, "windowless session")
            assertEquals(
                listOf(
                    WindowSummary(8u, 1u, "remote.tail (2)", true),
                    WindowSummary(7u, 2u, "remote.tail (1)", false),
                    WindowSummary(9u, 4u, "logs", false, "logs"),
                ),
                listed[1].windowList,
                "index order with safe, collision-only labels",
            )
            assertEquals("zeta", listed[1].name, "raw safe session name beside the label")

            val core = ListingFakeCore()
            val service = FfiSessionService({ core }, Dispatchers.Unconfined, "work")
            val host = savedHost()
            val session = service.listSessions(host).single()
            assertEquals(
                listOf(WindowSummary(5u, 0u, "shell", true, "shell")),
                session.windowList,
                "listing carries windows",
            )
            val created = service.newSession(host, "fresh")
            assertEquals(
                SessionSummary(
                    7u,
                    "fresh",
                    1u,
                    0u,
                    formatCreatedTime(99u),
                    SessionTargetIdentity(123u, 1u, 99u),
                    name = "fresh",
                ),
                created.session,
                "created session summary",
            )
            assertEquals(WindowSummary(11u, 0u, "", true), created.window, "created session window")
            assertEquals(
                listOf<Any?>("session", "work", "fresh"),
                core.creations.last(),
                "session forwarding",
            )
            val window = service.newWindow(host, session, "logs")
            assertEquals(session, window.session, "window keeps the listed generation")
            assertEquals(
                WindowSummary(12u, 3u, "logs", false, "logs"),
                window.window,
                "created window",
            )
            assertEquals(
                listOf<Any?>("window", "work", 1uL, identity, "logs"),
                core.creations.last(),
                "window forwarding",
            )
            assertEquals(
                "",
                service.newWindow(host, session, "\u0007").window.displayName,
                "unsafe names are not shown",
            )
            expectSuspendThrows<IllegalStateException> {
                service.newWindow(host, session.copy(identity = null), "x")
            }
            // Creation failures explain what happened to the target, never that a response was
            // invalid.
            for ((error, kind, message) in
                listOf(
                    Triple(
                        TntmuxException.TargetChanged(RetryClass.NEEDS_USER),
                        SessionFailureKind.PROTOCOL,
                        "The tmux server or session changed. Refresh and try again.",
                    ),
                    Triple(
                        TntmuxException.SessionNotFound("secret", RetryClass.NEEDS_USER),
                        SessionFailureKind.PROTOCOL,
                        "That tmux session no longer exists. Refresh and try again.",
                    ),
                    Triple(
                        TntmuxException.Rejected(
                            RejectionReason.COMMAND_REJECTED,
                            RetryClass.FATAL,
                            null,
                        ),
                        SessionFailureKind.PROTOCOL,
                        "tmux did not create it as asked. Refresh and check before trying again.",
                    ),
                    Triple(
                        TntmuxException.Protocol(RetryClass.TRANSIENT),
                        SessionFailureKind.PROTOCOL,
                        "tmux did not confirm creation. Refresh before trying again.",
                    ),
                    Triple(
                        TntmuxException.InvalidArgument(
                            InvalidArgumentReason.INVALID_NAME,
                            RetryClass.FATAL,
                        ),
                        SessionFailureKind.PROTOCOL,
                        "Choose a valid tmux name.",
                    ),
                    Triple(
                        TntmuxException.Rejected(
                            RejectionReason.REPLACEMENT_WINDOW_NOT_REMOVED,
                            RetryClass.FATAL,
                            null,
                        ),
                        SessionFailureKind.PROTOCOL,
                        "The tmux target changed, and the window created in its replacement could not be removed.",
                    ),
                    Triple(
                        TntmuxException.Timeout(
                            TimeoutOperation.REQUEST_DEADLINE,
                            RetryClass.TRANSIENT,
                        ),
                        SessionFailureKind.CONNECTION,
                        "The connection was interrupted; tmux may have created it. Refresh before trying again.",
                    ),
                    Triple(
                        TntmuxException.Closed(RetryClass.FATAL),
                        SessionFailureKind.CLOSED,
                        "The SSH connection closed before tmux confirmed it. Refresh before trying again.",
                    ),
                    Triple(
                        TntmuxException.RetryableTransport(RetryClass.TRANSIENT),
                        SessionFailureKind.CONNECTION,
                        "The connection was interrupted; tmux may have created it. Refresh before trying again.",
                    ),
                    Triple(
                        TntmuxException.Internal(RetryClass.TRANSIENT),
                        SessionFailureKind.INTERNAL,
                        "The connection was interrupted; tmux may have created it. Refresh before trying again.",
                    ),
                    // Never reached tmux at all: the listing's message is accurate, with what a
                    // Tailscale SSH host needs.
                    Triple(
                        TntmuxException.Connect(RetryClass.TRANSIENT),
                        SessionFailureKind.CONNECTION,
                        "${SessionFailureKind.CONNECTION.userMessage()} Tailscale must be on and signed in on this phone.",
                    ),
                    Triple(
                        TntmuxException.TmuxMissing(RetryClass.NEEDS_USER),
                        SessionFailureKind.TMUX_MISSING,
                        SessionFailureKind.TMUX_MISSING.userMessage(),
                    ),
                    Triple(
                        TntmuxException.TmuxTooOld("3.1", RetryClass.NEEDS_USER),
                        SessionFailureKind.TMUX_TOO_OLD,
                        tmuxTooOldMessage("3.1"),
                    ),
                    Triple(
                        TntmuxException.TmuxTooOld(null, RetryClass.NEEDS_USER),
                        SessionFailureKind.TMUX_TOO_OLD,
                        SessionFailureKind.TMUX_TOO_OLD.userMessage(),
                    ),
                )) {
                core.failure = error
                val window =
                    expectSuspendThrows<SessionListFailure> {
                        service.newWindow(host, session, "x")
                    }
                assertEquals(
                    kind to message,
                    window.kind to window.message,
                    "typed creation failure",
                )
                assertEquals(
                    message,
                    expectSuspendThrows<SessionListFailure> { service.newSession(host, "x") }
                        .message,
                    "session failure",
                )
            }
            // Client sizes read the tile's own generation, show safe names and stay in tmux's
            // limits.
            core.failure = null
            val tile = SessionTargetIdentity(123u, 1u, 0u)
            assertEquals(
                listOf(
                    TmuxClientSize("/dev/pts/1", 120, 40),
                    TmuxClientSize("tmux client", 512, 2),
                ),
                service.clientSizes(host, tile),
                "client sizes",
            )
            assertEquals(
                listOf<Any?>("clients", "work", identity),
                core.creations.last(),
                "client forwarding",
            )
            for ((error, message) in
                listOf(
                    TntmuxException.TargetChanged(RetryClass.NEEDS_USER) to
                        "This tile's tmux server changed. Reconnect it first.",
                    TntmuxException.Connect(RetryClass.TRANSIENT) to
                        "${SessionFailureKind.CONNECTION.userMessage()} Tailscale must be on and signed in on this phone.",
                )) {
                core.failure = error
                assertEquals(
                    message,
                    expectSuspendThrows<SessionListFailure> { service.clientSizes(host, tile) }
                        .message,
                    "client failure",
                )
            }
        }

    @Test
    fun ffiAdapterUsesOneBackgroundCoreAndMapsTypedErrorsWithoutDetails(): Unit = runBlocking {
        val dispatcher =
            Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "ffi-worker") }
                .asCoroutineDispatcher()
        try {
            var factoryCalls = 0
            val core = ListingFakeCore()
            val service =
                FfiSessionService(
                    coreFactory = {
                        factoryCalls += 1
                        core
                    },
                    dispatcher = dispatcher,
                )
            val host = savedHost()

            val sessions = service.listSessions(host)
            service.listSessions(host.copy(id = "second"))
            assertEquals(1, factoryCalls, "FFI core was not shared")
            assertTrue(
                core.callThread.orEmpty().startsWith("ffi-worker"),
                "blocking FFI ran on caller: ${core.callThread}",
            )
            assertEquals("devbox", core.lastHost?.name, "host address mapping")
            assertEquals(2222.toUShort(), core.lastHost?.port, "host port mapping")
            assertEquals("tntmux", core.lastHost?.user, "explicit Android user mapping")
            assertEquals("", core.lastSocket, "default tmux socket mapping")
            assertEquals("alpha", sessions.single().displayName, "FFI session mapping")

            val failures =
                listOf(
                    TntmuxException.Connect(RetryClass.TRANSIENT) to SessionFailureKind.CONNECTION,
                    TntmuxException.RetryableTransport(RetryClass.TRANSIENT) to
                        SessionFailureKind.CONNECTION,
                    TntmuxException.TargetChanged(RetryClass.NEEDS_USER) to
                        SessionFailureKind.PROTOCOL,
                    TntmuxException.Auth(RetryClass.NEEDS_USER) to
                        SessionFailureKind.AUTHENTICATION,
                    TntmuxException.CheckReauth(
                        "https://login.tailscale.com/a/secret",
                        RetryClass.NEEDS_USER,
                    ) to SessionFailureKind.SIGN_IN,
                    TntmuxException.HostKeySource(RetryClass.NEEDS_USER) to
                        SessionFailureKind.AUTHENTICATION,
                    TntmuxException.Protocol(RetryClass.TRANSIENT) to SessionFailureKind.PROTOCOL,
                    TntmuxException.Busy(BusyReason.GEOMETRY_PENDING, RetryClass.FATAL) to
                        SessionFailureKind.PROTOCOL,
                    TntmuxException.InvalidArgument(
                        InvalidArgumentReason.INVALID_NAME,
                        RetryClass.FATAL,
                    ) to SessionFailureKind.PROTOCOL,
                    TntmuxException.Rejected(
                        RejectionReason.COMMAND_REJECTED,
                        RetryClass.FATAL,
                        null,
                    ) to SessionFailureKind.PROTOCOL,
                    TntmuxException.WindowGone(RetryClass.NEEDS_USER) to
                        SessionFailureKind.PROTOCOL,
                    TntmuxException.PaneGone(RetryClass.NEEDS_USER) to SessionFailureKind.PROTOCOL,
                    TntmuxException.TmuxMissing(RetryClass.NEEDS_USER) to
                        SessionFailureKind.TMUX_MISSING,
                    TntmuxException.TmuxTooOld("3.1", RetryClass.NEEDS_USER) to
                        SessionFailureKind.TMUX_TOO_OLD,
                    TntmuxException.TmuxTooOld(null, RetryClass.NEEDS_USER) to
                        SessionFailureKind.TMUX_TOO_OLD,
                    TntmuxException.SessionNotFound("secret session", RetryClass.NEEDS_USER) to
                        SessionFailureKind.PROTOCOL,
                    TntmuxException.Closed(RetryClass.FATAL) to SessionFailureKind.CLOSED,
                    TntmuxException.Internal(RetryClass.TRANSIENT) to SessionFailureKind.INTERNAL,
                    TntmuxException.PinStore(RetryClass.NEEDS_USER) to SessionFailureKind.INTERNAL,
                )
            failures.forEach { (ffiError, expectedKind) ->
                core.failure = ffiError
                val failure = expectSuspendThrows<SessionListFailure> { service.listSessions(host) }
                assertEquals(expectedKind, failure.kind, "typed FFI failure mapping")
                assertFalse(failure.message.orEmpty().contains("secret"), "raw FFI detail leaked")
            }
            // A Tailscale SSH host that can't be reached says what this phone needs.
            core.failure = TntmuxException.Connect(RetryClass.TRANSIENT)
            assertEquals(
                "${SessionFailureKind.CONNECTION.userMessage()} Tailscale must be on and signed in on this phone.",
                expectSuspendThrows<SessionListFailure> { service.listSessions(host) }.message,
                "Tailscale SSH reach hint",
            )

            val contact =
                HostKeyFirstContact(
                    "host",
                    22u,
                    "ssh-ed25519",
                    "SHA256:shown",
                    "ssh-ed25519 key",
                    emptyList(),
                )
            core.failure = TntmuxException.HostKeyUnknown(contact, RetryClass.NEEDS_USER)
            assertEquals(
                contact,
                expectSuspendThrows<SessionTrustRequired> { service.listSessions(host) }.contact,
                "unknown key lost structured prompt data",
            )
            core.failure =
                TntmuxException.HostKeyMismatch(
                    "host",
                    22u,
                    "ssh-ed25519",
                    listOf("SHA256:old"),
                    "SHA256:new",
                    RetryClass.NEEDS_USER,
                )
            assertFalse(
                expectSuspendThrows<SessionTrustHardFail> { service.listSessions(host) }.revoked,
                "mismatch became revoked",
            )
            core.failure =
                TntmuxException.HostKeyRevoked(
                    "host",
                    22u,
                    "ssh-ed25519",
                    "SHA256:bad",
                    RetryClass.NEEDS_USER,
                )
            assertTrue(
                expectSuspendThrows<SessionTrustHardFail> { service.listSessions(host) }.revoked,
                "revoked key lost typed hard-fail state",
            )

            core.failure = IllegalStateException("secret identity /data/key")
            val unexpected = expectSuspendThrows<SessionListFailure> { service.listSessions(host) }
            assertEquals(SessionFailureKind.INTERNAL, unexpected.kind, "unexpected failure mapping")
            assertFalse(unexpected.message.orEmpty().contains("secret"), "unexpected detail leaked")
        } finally {
            dispatcher.close()
        }
    }

    @Test
    fun hostKeyFailuresAreAuthenticationFailures() {
        // A session call turns these into trust prompts first
        // (`ffiAdapterUsesOneBackgroundCoreAndMapsTypedErrorsWithoutDetails`); this is the kind
        // each one is.
        val contact =
            HostKeyFirstContact(
                "host",
                22u,
                "ssh-ed25519",
                "SHA256:shown",
                "ssh-ed25519 key",
                emptyList(),
            )
        listOf(
                TntmuxException.HostKeyUnknown(contact, RetryClass.NEEDS_USER),
                TntmuxException.HostKeyMismatch(
                    "host",
                    22u,
                    "ssh-ed25519",
                    listOf("SHA256:old"),
                    "SHA256:new",
                    RetryClass.NEEDS_USER,
                ),
                TntmuxException.HostKeyRevoked(
                    "host",
                    22u,
                    "ssh-ed25519",
                    "SHA256:bad",
                    RetryClass.NEEDS_USER,
                ),
            )
            .forEach { error ->
                assertEquals(
                    SessionFailureKind.AUTHENTICATION,
                    error.failureKind(),
                    "${error::class.simpleName}",
                )
            }
    }
}
