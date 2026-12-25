package com.tntmux.core.tmux

import com.tntmux.core.connections.toCoreHostConfig
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.SavedHost
import com.tntmux.core.testing.FakeConnection
import com.tntmux.core.testing.FakeTerminalService
import com.tntmux.core.testing.NoSignIns
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.snapshot
import com.tntmux.core.workspace.HostCheckFailed
import com.tntmux.core.workspace.PaneCommand as WorkspacePaneCommand
import com.tntmux.core.workspace.TerminalConnection
import com.tntmux.core.workspace.TerminalListener
import com.tntmux.core.workspace.TmuxEdit
import com.tntmux.core.workspace.grid
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.EventListener
import com.tntmux.ffi.ExecResult
import com.tntmux.ffi.HostConfig
import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.HostPin
import com.tntmux.ffi.NoHandle
import com.tntmux.ffi.PaneCommand
import com.tntmux.ffi.PaneMetadata
import com.tntmux.ffi.PaneOutputLeases
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.SessionHandle
import com.tntmux.ffi.SessionIdentity
import com.tntmux.ffi.SessionSnapshot
import com.tntmux.ffi.StructureEvent
import com.tntmux.ffi.StructureKind
import com.tntmux.ffi.TntmuxCore
import com.tntmux.ffi.TntmuxException
import com.tntmux.ffi.WindowGrid
import com.tntmux.ffi.use
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real app adapter, faithful generated NoHandle boundary, no network. */
class TerminalFfiAdapterTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun outputWindowAdapterPreservesDemandFreshSnapshotDispatcherAndFailures() = runBlocking {
        val dispatcherThread = AtomicReference<Thread>()
        Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "terminal-output-adapter-contract").also(dispatcherThread::set)
            }
            .asCoroutineDispatcher()
            .use { dispatcher ->
                val core = AdapterCore()
                val connection =
                    FfiTerminalService(core, NoSignIns, dispatcher)
                        .openChecked(host, 42u, null, AdapterListener())
                try {
                    val identity = SessionIdentity(123u, 100u, 101u)
                    val paused = core.testHandle.screen.copy(watermark = 124u, identity = identity)
                    core.testHandle.outputScreen = paused
                    assertSame(paused, connection.setOutputWindow(null))
                    val resumed = paused.copy(watermark = ULong.MAX_VALUE)
                    core.testHandle.outputScreen = resumed
                    val fresh = connection.setOutputWindow(ULong.MAX_VALUE)
                    assertSame(resumed, fresh)
                    assertEquals(ULong.MAX_VALUE, fresh.watermark)
                    assertEquals(identity, fresh.identity)
                    assertEquals(listOf(null, ULong.MAX_VALUE), core.testHandle.outputWindows)
                    for (failure in
                        listOf(
                            TntmuxException.TargetChanged(RetryClass.NEEDS_USER),
                            TntmuxException.RetryableTransport(RetryClass.TRANSIENT),
                            CancellationException("native call cancelled"),
                        )) {
                        core.testHandle.failure = failure
                        val actual = caught { connection.setOutputWindow(7u) }
                        if (failure is CancellationException) {
                            // Coroutine stacktrace recovery may copy cancellation across
                            // dispatchers.
                            assertEquals(failure.javaClass, actual.javaClass)
                            assertEquals(failure.message, actual.message)
                            assertTrue(actual === failure || actual.cause === failure)
                        } else {
                            assertSame(failure, actual)
                        }
                    }
                    assertEquals(List(5) { "output-window" }, core.testHandle.calls)
                    assertNotNull(dispatcherThread.get())
                    assertNotSame(Thread.currentThread(), dispatcherThread.get())
                    assertEquals(setOf(dispatcherThread.get()), core.testHandle.threads.toSet())
                } finally {
                    core.testHandle.failure = null
                    connection.detach()
                }
            }
        // Deterministically exercise queued dispatch and native-operation ownership
        // without relying on an executor race or a real blocking FFI call.
        runTest {
            val core = AdapterCore()
            val service = FfiTerminalService(core, NoSignIns, StandardTestDispatcher(testScheduler))
            val opening =
                async(start = CoroutineStart.UNDISPATCHED) {
                    service.openChecked(host, 42u, null, AdapterListener())
                }
            runCurrent()
            val connection = opening.await()
            try {
                core.testHandle.outputScreen = core.testHandle.screen.copy(watermark = 987u)
                val resume =
                    async(start = CoroutineStart.UNDISPATCHED) { connection.setOutputWindow(9u) }
                assertFalse(resume.isCompleted)
                assertTrue(core.testHandle.calls.isEmpty())
                runCurrent()
                assertSame(core.testHandle.outputScreen, resume.await())
                val pause =
                    async(start = CoroutineStart.UNDISPATCHED) { connection.setOutputWindow(null) }
                assertFalse(pause.isCompleted)
                assertEquals(listOf(9uL), core.testHandle.outputWindows)
                pause.cancel()
                runCurrent()
                assertTrue(caught { pause.await() } is CancellationException)
                assertEquals(listOf(9uL, null), core.testHandle.outputWindows)
                assertEquals(listOf("output-window", "output-window"), core.testHandle.calls)
            } finally {
                connection.detach()
            }
        }
    }

    @Test
    fun swapAdapterPreservesIdentityArgumentsAndExplicitUnsupportedFailure() = runBlocking {
        val core = AdapterCore()
        val connection =
            FfiTerminalService(core, NoSignIns, Dispatchers.Unconfined)
                .openChecked(host, 42u, null, AdapterListener())
        connection.claimWindow(99u)
        assertEquals(listOf(99uL), core.testHandle.claimedWindows)
        connection.swapPanes(99u, "layout", 7u, 123u)
        assertEquals(listOf("99/layout/7/123"), core.testHandle.swaps)
        core.testHandle.failure = TntmuxException.TargetChanged(RetryClass.NEEDS_USER)
        assertSame(core.testHandle.failure, caught { connection.swapPanes(99u, "old", 7u, 123u) })
        val unsupported = FakeConnection(snapshot()).also { it.swaps.unsupported = true }
        assertEquals(
            "Pane swapping is unavailable",
            caught { unsupported.swapPanes(2u, "layout", 7u, 8u) }?.message,
        )
    }

    @Test
    fun splitAndZoomAdaptersPassTheirPaneAndFailExplicitlyUnsupported() = runBlocking {
        val core = AdapterCore()
        val connection =
            FfiTerminalService(core, NoSignIns, Dispatchers.Unconfined)
                .openChecked(host, 42u, null, AdapterListener())
        connection.splitPane(99u, "layout", 7u, true)
        connection.splitPane(99u, "layout", 8u, false)
        connection.zoomPane(99u, "layout", 7u)
        assertEquals(
            listOf("split 99/layout/7/true", "split 99/layout/8/false", "zoom 99/layout/7"),
            core.testHandle.paneEdits,
        )
        core.testHandle.failure = TntmuxException.TargetChanged(RetryClass.NEEDS_USER)
        assertSame(core.testHandle.failure, caught { connection.splitPane(99u, "old", 7u, true) })
        assertSame(core.testHandle.failure, caught { connection.zoomPane(99u, "old", 7u) })
        val unsupported =
            object : TerminalConnection by FakeConnection(snapshot()) {
                override suspend fun splitPane(
                    windowId: ULong,
                    layoutToken: String,
                    paneId: ULong,
                    beside: Boolean,
                ) = super<TerminalConnection>.splitPane(windowId, layoutToken, paneId, beside)

                override suspend fun zoomPane(windowId: ULong, layoutToken: String, paneId: ULong) =
                    super<TerminalConnection>.zoomPane(windowId, layoutToken, paneId)
            }
        assertEquals(
            "Pane splitting is unavailable",
            caught { unsupported.splitPane(2u, "layout", 7u, true) }?.message,
        )
        assertEquals(
            "Pane zooming is unavailable",
            caught { unsupported.zoomPane(2u, "layout", 7u) }?.message,
        )
    }

    @Test
    fun renameAndKillAdaptersPassTheirTargetAndFailExplicitlyUnsupported() = runBlocking {
        val core = AdapterCore()
        val connection =
            FfiTerminalService(core, NoSignIns, Dispatchers.Unconfined)
                .openChecked(host, 42u, null, AdapterListener())
        for (edit in
            listOf(
                TmuxEdit.RenameWindow(99u, "it's #1"),
                TmuxEdit.RenameSession("box"),
                TmuxEdit.KillPane(8u),
                TmuxEdit.KillWindow(99u),
                TmuxEdit.KillSession,
            )) connection.edit(edit)
        assertEquals(
            listOf(
                "rename-window 99/it's #1",
                "rename-session box",
                "kill-pane 8",
                "kill-window 99",
                "kill-session",
            ),
            core.testHandle.manages,
        )
        core.testHandle.failure = TntmuxException.TargetChanged(RetryClass.NEEDS_USER)
        assertSame(core.testHandle.failure, caught { connection.edit(TmuxEdit.KillWindow(99u)) })
        val unsupported =
            object : TerminalConnection by FakeConnection(snapshot()) {
                override suspend fun edit(edit: TmuxEdit) = super<TerminalConnection>.edit(edit)
            }
        assertEquals(
            "Renaming and killing are unavailable",
            caught { unsupported.edit(TmuxEdit.KillSession) }?.message,
        )
    }

    @Test
    fun refreshPausedPaneAdapterForwardsPaneIdAndPropagatesErrors() = runBlocking {
        val core = AdapterCore()
        val connection =
            FfiTerminalService(core, NoSignIns, Dispatchers.Unconfined)
                .openChecked(host, 42u, null, AdapterListener())
        val refreshed = connection.refreshPausedPane(7u)
        assertEquals(listOf(7uL), core.testHandle.pausedRefreshes)
        assertEquals(42uL, refreshed.sessionId)
        core.testHandle.failure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        assertSame(core.testHandle.failure, caught { connection.refreshPausedPane(7u) })
    }

    @Test
    fun adapterWithoutDividerSupportFailsExplicitly() = runBlocking {
        val connection =
            object : TerminalConnection by FakeConnection(snapshot()) {
                override suspend fun resizeDivider(
                    windowId: ULong,
                    layoutToken: String,
                    dividerId: UInt,
                    cells: Int,
                ) = super<TerminalConnection>.resizeDivider(windowId, layoutToken, dividerId, cells)
            }
        assertEquals(
            "Divider resizing is unavailable",
            caught { connection.resizeDivider(2u, "layout", 0u, 1) }?.message,
        )
    }

    @Test
    fun dividerAdapterPreservesExactArgumentsAndFailure() = runBlocking {
        val core = AdapterCore()
        val connection =
            FfiTerminalService(core, NoSignIns, Dispatchers.Unconfined)
                .openChecked(host, 42u, null, AdapterListener())
        connection.resizeDivider(99u, "exact layout", 17u, -4)
        assertEquals(listOf("99/exact layout/17/-4"), core.testHandle.dividers)
        core.testHandle.failure = TntmuxException.TargetChanged(RetryClass.NEEDS_USER)
        assertSame(core.testHandle.failure, caught { connection.resizeDivider(99u, "old", 17u, 1) })
    }

    private val host =
        SavedHost("selected-id", "Selected", "selected.tail", port = 2222, user = "exact-user")

    @Test
    fun checkedOpenAndSharedHostCheckPreserveIdentityCredentialsAndTypedFailures() = runBlocking {
        val compatibility = FakeTerminalService()
        compatibility.checkHost(host)
        assertEquals(0, compatibility.openCalls)
        for (flavor in listOf(AuthFlavor.TAILSCALE_SSH, AuthFlavor.PASSWORD)) {
            val core = AdapterCore()
            val selected = host.copy(authFlavor = flavor)
            val service = FfiTerminalService(core, NoSignIns, Dispatchers.Unconfined, "socket")
            val expected = SessionIdentity(123u, 100u, 101u)
            service.checkHost(selected)
            service.openChecked(selected, 42u, expected, AdapterListener()).detach()
            assertEquals(listOf(expected), core.identities)
            assertEquals(listOf(selected.toCoreHostConfig() to listOf("true")), core.execs)
            assertEquals("\$42", core.opens.single().second)
            assertEquals("socket", core.opens.single().third)
            // A password host names its saved password by id; the core fetches the secret itself.
            val passwordId = if (flavor == AuthFlavor.PASSWORD) host.id else null
            assertEquals(passwordId, core.execs.single().first.passwordId)
            assertEquals(passwordId, core.opens.single().first.passwordId)
            // A check that runs but doesn't exit 0 is typed with what it got, and retries by
            // itself.
            core.exitCode = 1
            assertEquals(
                "The SSH connection check failed (exit 1).",
                (caught { service.checkHost(selected) } as HostCheckFailed).message,
            )
            core.exitCode = null
            assertEquals(
                "The SSH connection check failed (no exit status).",
                (caught { service.checkHost(selected) } as HostCheckFailed).message,
            )
            core.failure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
            assertSame(core.failure, caught { service.checkHost(selected) })
        }
    }

    @Test
    fun everyAuthenticationFlavorForwardsExactHostSessionAndSocketWithoutCredentialLeakage() =
        runBlocking {
            for (flavor in AuthFlavor.entries) {
                val core = AdapterCore()
                val selected = host.copy(authFlavor = flavor, keyId = "key-0123456789abcdef")
                val service =
                    FfiTerminalService(core, NoSignIns, Dispatchers.Unconfined, "named-socket")
                val connection =
                    service.openChecked(selected, ULong.MAX_VALUE, null, AdapterListener())
                assertEquals(
                    listOf(
                        Triple(selected.toCoreHostConfig(), "\$${ULong.MAX_VALUE}", "named-socket"),
                    ),
                    core.opens,
                )
                assertEquals(
                    if (flavor == AuthFlavor.PASSWORD) host.id else null,
                    core.opens.single().first.passwordId,
                )
                assertEquals(
                    if (flavor == AuthFlavor.SSH_KEY) "key-0123456789abcdef" else null,
                    core.opens.single().first.keyId,
                )
                connection.detach()
                assertTrue(core.testHandle.uniffiIsDestroyed)
            }
        }

    @Test
    fun absentCredentialsAndCredentialFailureStayExactAndNeverOpenAnUnownedHandle() = runBlocking {
        val core = AdapterCore()
        val service = FfiTerminalService(core, NoSignIns, Dispatchers.Unconfined)
        service
            .openChecked(host.copy(authFlavor = AuthFlavor.PASSWORD), 0u, null, AdapterListener())
            .detach()
        assertEquals(host.id, core.opens.single().first.passwordId)
        assertEquals("\$0", core.opens.single().second)
        assertEquals("", core.opens.single().third)
        // The core reports a saved password it couldn't read, typed; nothing is opened.
        for (failure in
            listOf(
                TntmuxException.CredentialUnavailable(true, RetryClass.NEEDS_USER),
                TntmuxException.CredentialUnavailable(false, RetryClass.TRANSIENT),
            )) {
            core.failure = failure
            assertSame(
                failure,
                caught {
                    service.openChecked(
                        host.copy(authFlavor = AuthFlavor.PASSWORD),
                        42u,
                        null,
                        AdapterListener(),
                    )
                },
            )
            assertEquals(1, core.opens.size)
        }
    }

    @Test
    fun snapshotInputPasteSizingFlowAndContinuePreserveExactArgumentsAndOrder() = runBlocking {
        val core = AdapterCore()
        val connection =
            FfiTerminalService(core, NoSignIns, Dispatchers.Unconfined)
                .openChecked(host, 42u, null, AdapterListener())
        assertSame(core.testHandle.screen, connection.snapshot())
        val keys = byteArrayOf(0, 27, -1, 13)
        val paste = "literal\n\u001b[200~é".encodeToByteArray()
        connection.sendBytes(ULong.MAX_VALUE, keys, 50u)
        connection.sendPaste(7u, paste, true)
        connection.sendPaste(8u, byteArrayOf(), false)
        assertEquals(
            WindowGrid(512u, 256u),
            connection.sizeWindow(ULong.MAX_VALUE, WindowGrid(512u, 256u), true),
        )
        assertEquals(WindowGrid(80u, 24u), connection.sizeWindow(7u, null, false))
        connection.enableFlowControl(UInt.MAX_VALUE)
        connection.continuePane(ULong.MAX_VALUE)
        connection.exitPaneMode(ULong.MAX_VALUE)
        connection.skipOutput()
        assertEquals(
            listOf(
                "snapshot",
                "keys",
                "paste",
                "paste",
                "window-size",
                "window-size",
                "flow",
                "continue",
                "exit-mode",
                "skip",
            ),
            core.testHandle.calls,
        )
        // Keys carry their program's quiet gap before Enter to the core (docs/program-plugins.md,
        // "Where it plugs in").
        assertEquals(listOf(50u), core.testHandle.enterGaps)
        assertEquals(
            listOf(Triple(ULong.MAX_VALUE, WindowGrid(512u, 256u), true), Triple(7uL, null, false)),
            core.testHandle.windowRequests,
        )
        assertEquals(listOf(ULong.MAX_VALUE), core.testHandle.keys.map { it.first })
        assertArrayEquals(keys, core.testHandle.keys.single().second)
        assertEquals(
            listOf(7uL to true, 8uL to false),
            core.testHandle.pastes.map { it.first to it.third },
        )
        assertArrayEquals(paste, core.testHandle.pastes.first().second)
        assertArrayEquals(byteArrayOf(), core.testHandle.pastes.last().second)
        assertEquals(listOf(UInt.MAX_VALUE), core.testHandle.flow)
        assertEquals(listOf(ULong.MAX_VALUE), core.testHandle.continues)
        assertEquals(listOf(ULong.MAX_VALUE), core.testHandle.modeExits)
        connection.detach()
    }

    @Test
    fun nativeCallbacksPreserveSequencePanePayloadStructureAndClosureIdentity() = runBlocking {
        val core = AdapterCore()
        val listener = AdapterListener()
        val connection =
            FfiTerminalService(core, NoSignIns, Dispatchers.Unconfined)
                .openChecked(host, 42u, null, listener)
        val event = StructureEvent(StructureKind.LAYOUT_CHANGE, null, 2u, 7u, null, "exact-layout")
        val bytes = byteArrayOf(0, 27, -1)
        val adapter = core.listener!!
        adapter.onPaneDelta(ULong.MAX_VALUE, 91u, bytes, 90u)
        adapter.onStructure(92u, event, 91u)
        adapter.onPaneMetadata(94u, PaneMetadata.Title(7u, "editor: café"), 80u)
        adapter.onPaneMetadata(
            95u,
            PaneMetadata.Command(7u, PaneCommand("less", true, "copy-mode")),
            94u,
        )
        adapter.onResyncRequired(100u)
        adapter.onClosed(CloseReason.REMOTE_EXIT)
        assertEquals(
            listOf("delta", "structure", "title", "command", "resync", "closed"),
            listener.calls,
        )
        assertEquals(Triple(ULong.MAX_VALUE, 91uL, bytes), listener.delta)
        assertSame(bytes, listener.delta!!.third)
        assertEquals(92uL, listener.structure!!.first)
        assertSame(event, listener.structure!!.second)
        assertEquals(Triple(94uL, 7uL, "editor: café"), listener.title)
        assertEquals(
            Triple(95uL, 7uL, WorkspacePaneCommand("less", true, "copy-mode")),
            listener.command,
        )
        // Each event's previous sequence passes through as is (a window lease's skip).
        assertEquals(listOf(90uL, 91uL, 80uL, 94uL), listener.previous)
        assertEquals(100uL, listener.resync)
        assertEquals(CloseReason.REMOTE_EXIT, listener.reason)
        connection.detach()
    }

    @Test
    fun aSessionsOutputLeaseIsBoundBeforeItOpensAndEndsWithItOrAFailedOpen() = runBlocking {
        val leases =
            object : PaneOutputLeases {
                val bound = mutableListOf<EventListener>()
                val released = mutableListOf<ULong>()

                override fun bind(core: TntmuxCore, listener: EventListener): ULong {
                    bound += listener
                    return 40uL + bound.size.toULong()
                }

                override fun release(lease: ULong) {
                    released += lease
                }
            }
        val core = AdapterCore()
        val listener = AdapterListener()
        val service =
            FfiTerminalService(core, NoSignIns, Dispatchers.Unconfined, outputLeases = leases)
        val connection = service.openChecked(host, 42u, null, listener)
        assertEquals(listOf(41uL), core.outputLeases)
        assertSame(
            "the lease routes to the session's own listener",
            core.listener,
            leases.bound.single(),
        )
        // Raw deliveries reach the session's listener like any other.
        leases.bound.single().onPaneDelta(7u, 5u, byteArrayOf(1), 4u)
        assertEquals(listOf("delta"), listener.calls)
        assertTrue(leases.released.isEmpty())
        core.listener!!.onClosed(CloseReason.DETACHED)
        assertEquals("the lease ends with the session", listOf(41uL), leases.released)
        assertEquals(CloseReason.DETACHED, listener.reason)
        connection.detach()
        assertEquals(
            "and at detach, in case a shutdown never reports the close",
            listOf(41uL, 41uL),
            leases.released,
        )
        connection.detach()
        assertEquals("once", listOf(41uL, 41uL), leases.released)
        // A session that fails to open never closes: its lease ends at once.
        core.failure = TntmuxException.Closed(RetryClass.FATAL)
        assertTrue(
            caught { service.openChecked(host, 42u, null, AdapterListener()) }
                is TntmuxException.Closed,
        )
        assertEquals(listOf(41uL, 41uL, 42uL), leases.released)
        // Without raw output (a core that never registered) sessions keep the listener path.
        val plain = AdapterCore()
        FfiTerminalService(plain, NoSignIns, Dispatchers.Unconfined)
            .openChecked(host, 42u, null, AdapterListener())
            .detach()
        assertEquals(listOf(0uL), plain.outputLeases)
    }

    @Test
    fun trustOperationsUseSelectedEndpointExactPinAndInjectedCalendarDate() = runBlocking {
        val core = AdapterCore()
        val clock = Clock.fixed(Instant.parse("2026-10-11T23:30:00Z"), ZoneOffset.ofHours(2))
        val service = FfiTerminalService(core, NoSignIns, Dispatchers.Unconfined, clock = clock)
        val contact =
            HostKeyFirstContact(
                host.address,
                host.port.toUShort(),
                "ssh-ed25519",
                "SHA256:exact",
                "ssh-ed25519 AAAA",
                listOf("rsa-sha2-512"),
            )
        assertTrue(service.acceptHostKey(contact))
        core.acceptedResult = false
        assertFalse(service.acceptHostKey(contact))
        assertEquals(listOf(contact to "2026-10-12", contact to "2026-10-12"), core.accepts)
        assertSame(core.pins, service.listHostPins(host))
        assertEquals(listOf(host.address to host.port.toUShort()), core.endpoints)
        service.removeHostPin(core.pins.single())
        assertEquals(core.pins, core.removed)
        service.suspendConnections()
        assertEquals(1, core.suspensions)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun everyHandleCallWaitsForTheSuppliedDispatcher() = runTest {
        // Queued, never inline: each call is suspended until its dispatcher runs the native
        // operation. Deterministic,
        // unlike the executor race below, where a fast call may finish before its caller suspends.
        val core = AdapterCore()
        val service = FfiTerminalService(core, NoSignIns, StandardTestDispatcher(testScheduler))
        val opening =
            async(start = CoroutineStart.UNDISPATCHED) {
                service.openChecked(host, 42u, null, AdapterListener())
            }
        runCurrent()
        val connection = opening.await()
        suspend fun <T> queued(call: suspend () -> T): T {
            val pending = async(start = CoroutineStart.UNDISPATCHED) { call() }
            assertFalse(pending.isCompleted)
            runCurrent()
            return pending.await()
        }
        try {
            assertSame(core.testHandle.screen, queued { connection.snapshot() })
            queued { connection.sendBytes(7u, byteArrayOf(1), 0u) }
            queued { connection.sendPaste(7u, byteArrayOf(2), false) }
            assertEquals(WindowGrid(80u, 24u), queued { connection.sizeWindow(7u, null, false) })
            queued { connection.swapPanes(99u, "layout", 7u, 123u) }
            queued { connection.splitPane(99u, "layout", 7u, false) }
            queued { connection.zoomPane(99u, "layout", 7u) }
            queued { connection.edit(TmuxEdit.RenameWindow(99u, "name")) }
            queued { connection.edit(TmuxEdit.KillSession) }
            queued { connection.resizeDivider(99u, "layout", 1u, 2) }
            queued { connection.enableFlowControl(1u) }
            queued { connection.continuePane(7u) }
            queued { connection.exitPaneMode(7u) }
            queued { connection.skipOutput() }
            assertEquals(
                listOf(
                    "snapshot",
                    "keys",
                    "paste",
                    "window-size",
                    "swap",
                    "split",
                    "zoom",
                    "rename-window",
                    "kill-session",
                    "divider",
                    "flow",
                    "continue",
                    "exit-mode",
                    "skip",
                ),
                core.testHandle.calls,
            )
        } finally {
            connection.detach()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun blockingCoreAndHandleWorkRunOnTheSuppliedDispatcher() = runBlocking {
        val dispatcherThread = AtomicReference<Thread>()
        Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "terminal-adapter-contract").also(dispatcherThread::set)
            }
            .asCoroutineDispatcher()
            .use { dispatcher ->
                val core = AdapterCore()
                val service = FfiTerminalService(core, NoSignIns, dispatcher)
                val connection = service.openChecked(host, 42u, null, AdapterListener())
                connection.snapshot()
                connection.sendBytes(7u, byteArrayOf(1), 0u)
                connection.sendPaste(7u, byteArrayOf(2), false)
                connection.enableFlowControl(1u)
                connection.continuePane(7u)
                connection.exitPaneMode(7u)
                connection.skipOutput()
                service.acceptHostKey(
                    HostKeyFirstContact(
                        host.address,
                        host.port.toUShort(),
                        "ssh-ed25519",
                        "SHA256:exact",
                        "ssh-ed25519 AAAA",
                        emptyList(),
                    ),
                )
                service.listHostPins(host)
                service.removeHostPin(core.pins.single())
                service.suspendConnections()
                assertTrue(core.threads.isNotEmpty())
                assertTrue(core.testHandle.threads.isNotEmpty())
                assertNotNull(dispatcherThread.get())
                assertNotSame(Thread.currentThread(), dispatcherThread.get())
                assertEquals(setOf(dispatcherThread.get()), core.threads.toSet())
                assertEquals(setOf(dispatcherThread.get()), core.testHandle.threads.toSet())
                connection.detach() // Deliberately synchronous ownership release.
            }
        // A real executor can finish a tiny fake operation before withContext
        // returns. Also prove caller suspension/queued dispatch deterministically,
        // without sleeps or an assumption that an OS scheduling race hits a probe.
        runTest {
            val core = AdapterCore()
            val service = FfiTerminalService(core, NoSignIns, StandardTestDispatcher(testScheduler))
            val opening =
                async(start = CoroutineStart.UNDISPATCHED) {
                    service.openChecked(host, 42u, null, AdapterListener())
                }
            assertFalse(opening.isCompleted)
            assertTrue(core.opens.isEmpty())
            runCurrent()
            val connection = opening.await()
            val operations =
                listOf<suspend () -> Unit>(
                    { assertSame(core.testHandle.screen, connection.snapshot()) },
                    { connection.sendBytes(7u, byteArrayOf(1), 0u) },
                    { connection.sendPaste(7u, byteArrayOf(2), false) },
                    { connection.enableFlowControl(1u) },
                    { connection.continuePane(7u) },
                    { connection.exitPaneMode(7u) },
                    {
                        assertTrue(
                            service.acceptHostKey(
                                HostKeyFirstContact(
                                    host.address,
                                    host.port.toUShort(),
                                    "ssh-ed25519",
                                    "SHA256:exact",
                                    "ssh-ed25519 AAAA",
                                    emptyList(),
                                ),
                            ),
                        )
                    },
                    { assertSame(core.pins, service.listHostPins(host)) },
                    { service.removeHostPin(core.pins.single()) },
                    { service.suspendConnections() },
                )
            for (operation in operations) {
                val before = core.testHandle.calls.toList()
                val coreCalls = core.threads.size
                val pending = async(start = CoroutineStart.UNDISPATCHED) { operation() }
                assertFalse(
                    "native work must not block or run inline on the caller",
                    pending.isCompleted,
                )
                assertEquals(before, core.testHandle.calls)
                assertEquals(coreCalls, core.threads.size)
                runCurrent()
                pending.await()
                assertEquals(
                    before.size + coreCalls + 1,
                    core.testHandle.calls.size + core.threads.size,
                )
            }
            assertEquals(
                listOf("snapshot", "keys", "paste", "flow", "continue", "exit-mode"),
                core.testHandle.calls,
            )
            connection.detach()
            assertTrue(core.testHandle.uniffiIsDestroyed)
        }
    }

    @Test
    fun nativeFailuresAndCancellationKeepIdentityAndDetachAlwaysDestroysExactlyOnce() =
        runBlocking {
            for (failure in
                listOf(
                    TntmuxException.Connect(RetryClass.TRANSIENT),
                    CancellationException("cancel native operation"),
                )) {
                val core = AdapterCore().apply { this.failure = failure }
                val service = FfiTerminalService(core, NoSignIns, Dispatchers.Unconfined)
                assertSame(
                    failure,
                    caught { service.openChecked(host, 42u, null, AdapterListener()) },
                )
                assertFalse(core.testHandle.uniffiIsDestroyed) // No handle was returned/owned.
                core.failure = null
                val connection = service.openChecked(host, 42u, null, AdapterListener())
                core.testHandle.failure = failure
                assertSame(failure, caught { connection.snapshot() })
                assertSame(failure, caught { connection.sendBytes(7u, byteArrayOf(1), 0u) })
                assertSame(failure, caught { connection.sendPaste(7u, byteArrayOf(2), true) })
                assertSame(
                    failure,
                    caught { connection.sizeWindow(7u, WindowGrid(80u, 24u), true) },
                )
                assertSame(failure, caught { connection.enableFlowControl(1u) })
                assertSame(failure, caught { connection.continuePane(7u) })
                assertSame(failure, caught { connection.exitPaneMode(7u) })
                assertSame(failure, caught { connection.detach() })
                connection.detach()
                assertTrue(core.testHandle.uniffiIsDestroyed)
                assertEquals(listOf("detach", "destroy"), core.testHandle.calls.takeLast(2))
                assertEquals(1, core.testHandle.calls.count { it == "detach" })
                assertEquals(1, core.testHandle.calls.count { it == "destroy" })
            }
        }

    private suspend fun caught(action: suspend () -> Unit): Throwable {
        try {
            action()
        } catch (failure: Throwable) {
            return failure
        }
        throw AssertionError("Expected the original failure")
    }
}

private class AdapterCore : TntmuxCore(NoHandle) {
    val testHandle = AdapterHandle()
    val opens = mutableListOf<Triple<HostConfig, String, String>>()
    val identities = mutableListOf<SessionIdentity>()
    val execs = mutableListOf<Pair<HostConfig, List<String>>>()
    var exitCode: Int? = 0
    val accepts = mutableListOf<Pair<HostKeyFirstContact, String>>()
    val endpoints = mutableListOf<Pair<String, UShort>>()
    val removed = mutableListOf<HostPin>()
    val threads = mutableListOf<Thread>()
    val pins = listOf(HostPin("selected.tail", 2222u, "ssh-ed25519", "SHA256:exact", "2026-10-11"))
    var listener: EventListener? = null
    var acceptedResult = true
    var suspensions = 0
    var failure: Exception? = null

    private fun record() {
        threads += Thread.currentThread()
        failure?.let { throw it }
    }

    val outputLeases = mutableListOf<ULong>()

    override fun openSession(
        host: HostConfig,
        session: String,
        socketName: String,
        expected: SessionIdentity?,
        listener: EventListener,
        outputLease: ULong,
    ): SessionHandle {
        expected?.let { identities += it }
        outputLeases += outputLease
        record()
        opens += Triple(host, session, socketName)
        this.listener = listener
        return testHandle
    }

    override fun exec(host: HostConfig, argv: List<String>): ExecResult {
        record()
        execs += host to argv
        return ExecResult(exitCode, byteArrayOf(), byteArrayOf())
    }

    override fun acceptHostKey(contact: HostKeyFirstContact, pinnedOn: String): Boolean {
        record()
        accepts += contact to pinnedOn
        return acceptedResult
    }

    override fun listHostPins(host: String, port: UShort): List<HostPin> {
        record()
        endpoints += host to port
        return pins
    }

    override fun removeHostPin(pin: HostPin) {
        record()
        removed += pin
    }

    override fun `suspend`() {
        record()
        suspensions++
    }
}

private class AdapterHandle : SessionHandle(NoHandle) {
    val swaps = mutableListOf<String>()

    override fun swapPanes(
        windowId: ULong,
        layoutToken: String,
        sourcePaneId: ULong,
        destinationPaneId: ULong,
    ) {
        record("swap")
        swaps += "$windowId/$layoutToken/$sourcePaneId/$destinationPaneId"
    }

    val paneEdits = mutableListOf<String>()

    override fun splitPane(windowId: ULong, layoutToken: String, paneId: ULong, beside: Boolean) {
        record("split")
        paneEdits += "split $windowId/$layoutToken/$paneId/$beside"
    }

    override fun zoomPane(windowId: ULong, layoutToken: String, paneId: ULong) {
        record("zoom")
        paneEdits += "zoom $windowId/$layoutToken/$paneId"
    }

    val manages = mutableListOf<String>()

    override fun renameWindow(windowId: ULong, name: String) {
        record("rename-window")
        manages += "rename-window $windowId/$name"
    }

    override fun renameSession(name: String) {
        record("rename-session")
        manages += "rename-session $name"
    }

    override fun killWindow(windowId: ULong) {
        record("kill-window")
        manages += "kill-window $windowId"
    }

    override fun killPane(paneId: ULong) {
        record("kill-pane")
        manages += "kill-pane $paneId"
    }

    override fun killSession() {
        record("kill-session")
        manages += "kill-session"
    }

    val dividers = mutableListOf<String>()

    override fun resizeDivider(windowId: ULong, layoutToken: String, dividerId: UInt, cells: Int) {
        record("divider")
        dividers += "$windowId/$layoutToken/$dividerId/$cells"
    }

    val screen = SessionSnapshot(123u, 42u, "exact session", emptyList(), null)
    var outputScreen = screen
    val outputWindows = mutableListOf<ULong?>()
    val calls = mutableListOf<String>()
    val threads = mutableListOf<Thread>()
    val keys = mutableListOf<Pair<ULong, ByteArray>>()
    val enterGaps = mutableListOf<UInt>()
    val pastes = mutableListOf<Triple<ULong, ByteArray, Boolean>>()
    val claimedWindows = mutableListOf<ULong>()
    val windowRequests = mutableListOf<Triple<ULong, WindowGrid?, Boolean>>()
    val flow = mutableListOf<UInt>()
    val continues = mutableListOf<ULong>()
    val pausedRefreshes = mutableListOf<ULong>()
    val modeExits = mutableListOf<ULong>()
    var failure: Exception? = null

    private fun record(name: String) {
        check(!uniffiIsDestroyed)
        calls += name
        threads += Thread.currentThread()
        failure?.let { throw it }
    }

    override fun snapshot(): SessionSnapshot {
        record("snapshot")
        return screen
    }

    override fun setOutputWindow(windowId: ULong?): SessionSnapshot {
        record("output-window")
        outputWindows += windowId
        return outputScreen
    }

    override fun sendBytes(paneId: ULong, bytes: ByteArray, enterGapMillis: UInt) {
        record("keys")
        keys += paneId to bytes.copyOf()
        enterGaps += enterGapMillis
    }

    override fun sendPaste(paneId: ULong, bytes: ByteArray, bracketed: Boolean) {
        record("paste")
        pastes += Triple(paneId, bytes.copyOf(), bracketed)
    }

    override fun claimWindow(windowId: ULong) {
        record("claim-window")
        claimedWindows += windowId
    }

    override fun sizeWindow(windowId: ULong, grid: WindowGrid?, acquire: Boolean): WindowGrid {
        record("window-size")
        windowRequests += Triple(windowId, grid, acquire)
        return grid ?: WindowGrid(80u, 24u)
    }

    override fun enableFlowControl(pauseAfterSecs: UInt) {
        record("flow")
        flow += pauseAfterSecs
    }

    override fun continuePane(paneId: ULong) {
        record("continue")
        continues += paneId
    }

    override fun refreshPausedPane(paneId: ULong): SessionSnapshot {
        record("refresh-paused")
        pausedRefreshes += paneId
        return screen
    }

    override fun exitPaneMode(paneId: ULong) {
        record("exit-mode")
        modeExits += paneId
    }

    override fun skipOutput() {
        record("skip")
    }

    override fun detach() {
        record("detach")
    }

    override fun destroy() {
        calls += "destroy"
        super.destroy()
    }
}

private class AdapterListener : TerminalListener {
    val calls = mutableListOf<String>()
    var delta: Triple<ULong, ULong, ByteArray>? = null
    var structure: Pair<ULong, StructureEvent>? = null
    var title: Triple<ULong, ULong, String>? = null
    var command: Triple<ULong, ULong, WorkspacePaneCommand>? = null
    var reason: CloseReason? = null
    var resync: ULong? = null
    val previous = mutableListOf<ULong>()

    override fun onPaneDelta(
        paneId: ULong,
        sequence: ULong,
        bytes: ByteArray,
        previousSequence: ULong,
    ) {
        calls += "delta"
        delta = Triple(paneId, sequence, bytes)
        previous += previousSequence
    }

    override fun onStructure(sequence: ULong, event: StructureEvent, previousSequence: ULong) {
        calls += "structure"
        structure = sequence to event
        previous += previousSequence
    }

    override fun onPaneTitle(
        sequence: ULong,
        paneId: ULong,
        title: String,
        previousSequence: ULong,
    ) {
        calls += "title"
        this.title = Triple(sequence, paneId, title)
        previous += previousSequence
    }

    override fun onPaneCommand(
        sequence: ULong,
        paneId: ULong,
        command: WorkspacePaneCommand,
        previousSequence: ULong,
    ) {
        calls += "command"
        this.command = Triple(sequence, paneId, command)
        previous += previousSequence
    }

    override fun onResyncRequired(latestSequence: ULong?) {
        calls += "resync"
        resync = latestSequence
    }

    override fun onClosed(reason: CloseReason) {
        calls += "closed"
        this.reason = reason
    }
}
