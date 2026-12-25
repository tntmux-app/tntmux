package com.tntmux

import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.SessionService
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.testing.SessionListTestTrust
import com.tntmux.core.testing.WorkspaceFixture
import com.tntmux.core.testing.host
import com.tntmux.core.testing.unavailableSessionRecovery
import com.tntmux.core.tmux.FfiSessionService
import com.tntmux.core.ui.UiMessage
import com.tntmux.core.workspace.WorkspacePhase
import com.tntmux.feature.sessions.SessionListUiState
import com.tntmux.feature.sessions.SessionListViewModel
import com.tntmux.ffi.HostConfig
import com.tntmux.ffi.NoHandle
import com.tntmux.ffi.SessionIdentity
import com.tntmux.ffi.SessionInfo
import com.tntmux.ffi.SessionWindows
import com.tntmux.ffi.TntmuxCore
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceSessionAdmissionTest {
    @Test
    fun exitAndIdleBackgroundCancelWorkBeforeNativeEntryAndAllowDeliberateForegroundRetry() =
        runTest {
            for (background in listOf(false, true)) {
                val f = WorkspaceFixture(this)
                // Listing work still suspended before the core is called.
                val gate = CompletableDeferred<Unit>()
                var nativeCalls = 0
                val core =
                    object : TntmuxCore(NoHandle) {
                        override fun listSessionWindows(
                            host: HostConfig,
                            socketName: String,
                        ): List<SessionWindows> {
                            nativeCalls++
                            assertEquals(host().id, host.passwordId)
                            return listOf(
                                SessionWindows(
                                    SessionInfo(
                                        42u,
                                        "kept",
                                        1u,
                                        0u,
                                        0u,
                                        SessionIdentity(123u, 1u, 0u),
                                    ),
                                    emptyList(),
                                ),
                            )
                        }
                    }
                val listing = FfiSessionService({ core }, StandardTestDispatcher(testScheduler))
                val service =
                    f.owner.ownSessionService(
                        SessionService { host ->
                            gate.await()
                            listing.listSessions(host)
                        },
                    )
                val vm =
                    SessionListViewModel(
                        host().copy(authFlavor = AuthFlavor.PASSWORD),
                        service,
                        backgroundScope,
                        trustService = SessionListTestTrust,
                        recoverConnections = ::unavailableSessionRecovery,
                    )
                testScheduler.runCurrent()
                assertEquals(SessionListUiState.Loading, vm.state.value)
                if (background) f.owner.uiBackgrounded() else f.owner.disconnectAll()
                testScheduler.runCurrent()
                assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
                assertTrue(vm.state.value is SessionListUiState.Failed)
                assertEquals(
                    UiMessage.Literal("Session loading stopped. Refresh to try again."),
                    (vm.state.value as SessionListUiState.Failed).message,
                )
                gate.complete(Unit)
                testScheduler.runCurrent()
                assertEquals(
                    "cancelled work must never start native listing after cleanup",
                    0,
                    nativeCalls,
                )
                f.owner.uiForegrounded()
                vm.retry()
                testScheduler.runCurrent()
                assertEquals(
                    "kept",
                    (vm.state.value as SessionListUiState.Content).sessions.single().displayName,
                )
                assertEquals(1, nativeCalls)
                f.finish()
            }
        }

    @Test
    fun exitJoinsQueuedIoBeforeReportingIdleAndQueuedCancellationNeverEntersNative() = runTest {
        val f = WorkspaceFixture(this)
        val queue = ArrayDeque<Runnable>()
        val dispatcher =
            object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    queue.add(block)
                }
            }
        var nativeCalls = 0
        val core =
            object : TntmuxCore(NoHandle) {
                override fun listSessionWindows(
                    host: HostConfig,
                    socketName: String,
                ): List<SessionWindows> {
                    nativeCalls++
                    return emptyList()
                }
            }
        val service = f.owner.ownSessionService(FfiSessionService({ core }, dispatcher))
        val listing = async { runCatching { service.listSessions(host()) } }
        testScheduler.runCurrent()
        assertEquals(1, queue.size)
        val exit = f.owner.disconnectAll()
        testScheduler.runCurrent()
        assertFalse(exit.isCompleted)
        assertEquals(WorkspacePhase.STOPPING, f.owner.state.value.phase)
        while (queue.isNotEmpty()) queue.remove().run()
        testScheduler.runCurrent()
        assertEquals(0, nativeCalls)
        assertTrue(listing.await().exceptionOrNull() is SessionListFailure)
        assertTrue(exit.isCompleted)
        assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
    }
}
