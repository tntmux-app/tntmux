package com.tntmux

import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.SessionService
import com.tntmux.core.testing.TerminalFixture
import com.tntmux.core.testing.host
import com.tntmux.feature.sessions.SessionListUiState
import com.tntmux.feature.sessions.SessionListViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionListLifecycleTest {

    private fun failCoreSuspension(fixture: TerminalFixture) {
        fixture.service.suspendFailure = IllegalStateException("native lifecycle drain failed")
        assertThrows(IllegalStateException::class.java) {
            runBlocking { fixture.service.suspendConnections() }
        }
    }

    @Test
    fun `session Retry confirms a failed core boundary before listing`() {
        val fixture = TerminalFixture()
        failCoreSuspension(fixture)
        assertEquals(1, fixture.service.suspendCalls)

        var listCalls = 0
        val sessions = SessionService {
            listCalls += 1
            if (fixture.service.boundaryFailedForTesting) {
                throw SessionListFailure(SessionFailureKind.CLOSED)
            }
            emptyList()
        }
        val viewModel =
            SessionListViewModel(
                initialHost = host(),
                service = sessions,
                scope = fixture.scope,
                trustService = fixture.service,
                recoverConnections = fixture.service::suspendConnections,
            )
        fixture.runCurrent()
        val failed = viewModel.state.value as SessionListUiState.Failed
        assertEquals(SessionFailureKind.CLOSED, failed.kind)
        assertEquals(1, listCalls)

        // The app has foregrounded and presents the existing session Retry.
        fixture.service.suspendFailure = null
        viewModel.retry()
        fixture.runCurrent()

        assertEquals(2, fixture.service.suspendCalls)
        assertEquals(2, listCalls)
        assertTrue(viewModel.state.value is SessionListUiState.Content)
    }

    @Test
    fun `toolbar Refresh confirms a full Closed boundary before listing`() {
        val fixture = TerminalFixture()
        failCoreSuspension(fixture)
        val sessions = SessionService {
            fixture.service.operationLog += "list"
            if (fixture.service.boundaryFailedForTesting) {
                throw SessionListFailure(SessionFailureKind.CLOSED)
            }
            emptyList()
        }
        val viewModel =
            SessionListViewModel(
                initialHost = host(),
                service = sessions,
                scope = fixture.scope,
                trustService = fixture.service,
                recoverConnections = fixture.service::suspendConnections,
            )
        fixture.runCurrent()
        val failed = viewModel.state.value as SessionListUiState.Failed
        assertEquals(SessionFailureKind.CLOSED, failed.kind)

        // Exercise the toolbar callback, which is visible alongside Retry.
        fixture.service.operationLog.clear()
        fixture.service.suspendFailure = null
        viewModel.refresh()
        fixture.runCurrent()

        assertEquals(listOf("suspend", "list"), fixture.service.operationLog)
        assertTrue(viewModel.state.value is SessionListUiState.Content)
    }

    @Test
    fun `retained Closed refresh confirms boundary before listing again`() {
        val fixture = TerminalFixture()
        val sessions = SessionService {
            fixture.service.operationLog += "list"
            if (fixture.service.boundaryFailedForTesting) {
                throw SessionListFailure(SessionFailureKind.CLOSED)
            }
            emptyList()
        }
        val viewModel =
            SessionListViewModel(
                initialHost = host(),
                service = sessions,
                scope = fixture.scope,
                trustService = fixture.service,
                recoverConnections = fixture.service::suspendConnections,
            )
        fixture.runCurrent()
        assertTrue(viewModel.state.value is SessionListUiState.Content)

        failCoreSuspension(fixture)
        viewModel.refresh()
        fixture.runCurrent()

        val retained = viewModel.state.value as SessionListUiState.Content
        assertTrue(retained.sessions.isEmpty())
        assertTrue(retained.refreshError != null)
        assertEquals(SessionFailureKind.CLOSED, retained.refreshFailureKind)

        // Dismiss affects presentation only; it must not erase the typed
        // recovery obligation behind the next ordinary Refresh action.
        viewModel.dismissRefreshError()
        val dismissed = viewModel.state.value as SessionListUiState.Content
        assertEquals(null, dismissed.refreshError)
        assertEquals(SessionFailureKind.CLOSED, dismissed.refreshFailureKind)

        fixture.service.operationLog.clear()
        fixture.service.suspendFailure = null
        viewModel.refresh()
        fixture.runCurrent()

        assertEquals(listOf("suspend", "list"), fixture.service.operationLog)
        val recovered = viewModel.state.value as SessionListUiState.Content
        assertEquals(null, recovered.refreshFailureKind)
        assertEquals(null, recovered.refreshError)
    }
}
