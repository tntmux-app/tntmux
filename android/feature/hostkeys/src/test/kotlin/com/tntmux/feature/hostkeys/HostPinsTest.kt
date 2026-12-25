package com.tntmux.feature.hostkeys

import com.tntmux.core.connections.HostTrustService
import com.tntmux.core.model.SavedHost
import com.tntmux.core.testing.host
import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.HostPin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HostPinsTest {
    private val alpha = SavedHost("alpha", "Alpha", "alpha.tail", user = "tim")
    private val beta = SavedHost("beta", "Beta", "beta.tail", port = 2222)
    private val first = HostPin("alpha.tail", 22u, "ssh-ed25519", "SHA256:first", "2026-10-10")
    private val second = HostPin("alpha.tail", 22u, "rsa-sha2-512", "SHA256:second", "2026-10-11")
    private val other = HostPin("beta.tail", 2222u, "ssh-ed25519", "SHA256:other", "2026-10-09")

    @Test
    fun loadIsSingleFlightAndPreservesExactOrderedPinsAndHost() = runTest {
        val gate = CompletableDeferred<List<HostPin>>()
        val service = Service().apply { list = { gate.await() } }
        val owner = HostPinsState(alpha, service, this)
        assertEquals(HostPinsUiState.Loading(alpha), owner.state.value)
        owner.reload()
        owner.confirmRemoval()
        owner.requestRemoval(first)
        owner.dismissRemoval()
        runCurrent()
        assertEquals(listOf(alpha), service.loads)
        owner.reload()
        gate.complete(listOf(second, first))
        runCurrent()
        assertEquals(HostPinsUiState.Ready(alpha, listOf(second, first)), owner.state.value)
        owner.updateHost(alpha)
        runCurrent()
        assertEquals(listOf(alpha), service.loads)
        assertTrue(service.removals.isEmpty())
        owner.close()
    }

    @Test
    fun loadFailureHasSafeExactMessageAndRetryCanRecoverToEmpty() = runTest {
        val service = Service().apply { list = { throw IllegalStateException("private details") } }
        val owner = HostPinsState(alpha, service, this)
        runCurrent()
        assertEquals(
            HostPinsUiState.Failed(alpha),
            owner.state.value,
        )
        owner.requestRemoval(first)
        owner.confirmRemoval()
        owner.dismissRemoval()
        assertTrue(service.removals.isEmpty())
        service.list = { emptyList() }
        owner.reload()
        assertEquals(HostPinsUiState.Loading(alpha), owner.state.value)
        runCurrent()
        assertEquals(HostPinsUiState.Ready(alpha, emptyList()), owner.state.value)
        assertEquals(listOf(alpha, alpha), service.loads)
        owner.close()
    }

    @Test
    fun confirmationIsExplicitExactAndDismissalNeverRemovesAnything() = runTest {
        val service = Service().apply { list = { listOf(first, second) } }
        val owner = HostPinsState(alpha, service, this)
        runCurrent()
        owner.confirmRemoval()
        owner.requestRemoval(other)
        assertEquals(HostPinsUiState.Ready(alpha, listOf(first, second)), owner.state.value)
        owner.requestRemoval(second)
        assertEquals(second, (owner.state.value as HostPinsUiState.Ready).confirming)
        owner.dismissRemoval()
        owner.confirmRemoval()
        assertEquals(HostPinsUiState.Ready(alpha, listOf(first, second)), owner.state.value)
        assertTrue(service.removals.isEmpty())
        owner.close()
    }

    @Test
    fun removalIsSingleFlightAndRefreshesOnlyAfterExactPinCompletes() = runTest {
        val gate = CompletableDeferred<Unit>()
        val service =
            Service().apply {
                list = { if (removals.isEmpty()) listOf(first, second) else listOf(first) }
                remove = { gate.await() }
            }
        val owner = HostPinsState(alpha, service, this)
        runCurrent()
        owner.requestRemoval(second)
        owner.confirmRemoval()
        owner.confirmRemoval()
        owner.reload()
        owner.requestRemoval(first)
        owner.dismissRemoval()
        assertEquals(
            HostPinsUiState.Ready(alpha, listOf(first, second), removing = true),
            owner.state.value,
        )
        runCurrent()
        assertEquals(listOf(second), service.removals)
        assertEquals(listOf(alpha), service.loads)
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(alpha, alpha), service.loads)
        assertEquals(HostPinsUiState.Ready(alpha, listOf(first)), owner.state.value)
        owner.close()
    }

    @Test
    fun failedRemovalKeepsPinsAndRequiresAnotherExplicitConfirmation() = runTest {
        val service =
            Service().apply {
                list = { listOf(first) }
                remove = { throw IllegalStateException("private error") }
            }
        val owner = HostPinsState(alpha, service, this)
        runCurrent()
        owner.requestRemoval(first)
        owner.confirmRemoval()
        runCurrent()
        assertEquals(
            HostPinsUiState.Ready(
                alpha,
                listOf(first),
                removeFailed = true,
            ),
            owner.state.value,
        )
        assertEquals(listOf(alpha), service.loads)
        owner.confirmRemoval()
        runCurrent()
        assertEquals(listOf(first), service.removals)
        owner.requestRemoval(first)
        assertFalse((owner.state.value as HostPinsUiState.Ready).removeFailed)
        service.remove = {}
        service.list = { emptyList() }
        owner.confirmRemoval()
        runCurrent()
        assertEquals(HostPinsUiState.Ready(alpha, emptyList()), owner.state.value)
        assertEquals(listOf(first, first), service.removals)
        owner.close()
    }

    @Test
    fun successfulRemovalWithFailedRefreshReportsLoadFailureNotFailedRemoval() = runTest {
        val service =
            Service().apply {
                list = {
                    if (loads.size == 1) listOf(first)
                    else throw IllegalStateException("read failure")
                }
            }
        val owner = HostPinsState(alpha, service, this)
        runCurrent()
        owner.requestRemoval(first)
        owner.confirmRemoval()
        runCurrent()
        assertEquals(listOf(first), service.removals)
        assertEquals(
            HostPinsUiState.Failed(alpha),
            owner.state.value,
        )
        service.list = { emptyList() }
        owner.reload()
        runCurrent()
        assertEquals(HostPinsUiState.Ready(alpha, emptyList()), owner.state.value)
        owner.close()
    }

    @Test
    fun lateOldHostLoadSuccessOrFailureCannotReplaceNewHostPins() = runTest {
        for (result in
            listOf(
                Result.success(listOf(first)),
                Result.failure(IllegalStateException("old failure")),
            )) {
            val gate = CompletableDeferred<Result<List<HostPin>>>()
            val service =
                Service().apply {
                    list = { host ->
                        if (host == alpha) withContext(NonCancellable) { gate.await().getOrThrow() }
                        else listOf(other)
                    }
                }
            val owner = HostPinsState(alpha, service, this)
            runCurrent()
            owner.updateHost(beta)
            assertEquals(HostPinsUiState.Loading(beta), owner.state.value)
            runCurrent()
            assertEquals(HostPinsUiState.Ready(beta, listOf(other)), owner.state.value)
            gate.complete(result)
            runCurrent()
            assertEquals(HostPinsUiState.Ready(beta, listOf(other)), owner.state.value)
            assertEquals(listOf(alpha, beta), service.loads)
            owner.close()
        }
    }

    @Test
    fun hostReplacementDropsOldConfirmationAndLateRemovalDoesNotReloadOldHost() = runTest {
        val gate = CompletableDeferred<Unit>()
        val service =
            Service().apply {
                list = { if (it == alpha) listOf(first) else listOf(other) }
                remove = { withContext(NonCancellable) { gate.await() } }
            }
        val owner = HostPinsState(alpha, service, this)
        runCurrent()
        owner.requestRemoval(first)
        owner.updateHost(beta)
        runCurrent()
        owner.confirmRemoval()
        assertTrue(service.removals.isEmpty())
        owner.updateHost(alpha)
        runCurrent()
        owner.requestRemoval(first)
        owner.confirmRemoval()
        runCurrent()
        owner.updateHost(beta)
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(HostPinsUiState.Ready(beta, listOf(other)), owner.state.value)
        assertEquals(listOf(first), service.removals)
        assertEquals(listOf(alpha, beta, alpha, beta), service.loads)
        owner.close()
    }

    @Test
    fun hostEditWithSameIdReloadsNewEndpointAndInvalidatesConfirmation() = runTest {
        val edited = alpha.copy(address = "moved.tail", port = 2022)
        val service = Service().apply { list = { if (it == alpha) listOf(first) else emptyList() } }
        val owner = HostPinsState(alpha, service, this)
        runCurrent()
        owner.requestRemoval(first)
        owner.updateHost(edited)
        runCurrent()
        owner.confirmRemoval()
        assertEquals(HostPinsUiState.Ready(edited, emptyList()), owner.state.value)
        assertEquals(listOf(alpha, edited), service.loads)
        assertTrue(service.removals.isEmpty())
        owner.close()
    }

    @Test
    fun cancellationIsNotConvertedToFailureAndReleasesRemovalBusyState() = runTest {
        val service = Service().apply { list = { throw CancellationException("canceled") } }
        val owner = HostPinsState(alpha, service, this)
        runCurrent()
        assertEquals(HostPinsUiState.Loading(alpha), owner.state.value)
        service.list = { listOf(first) }
        owner.reload()
        runCurrent()
        owner.requestRemoval(first)
        service.remove = { throw CancellationException("canceled") }
        owner.confirmRemoval()
        runCurrent()
        assertEquals(HostPinsUiState.Ready(alpha, listOf(first)), owner.state.value)
        assertEquals(listOf(alpha, alpha), service.loads)
        owner.close()
    }

    @Test
    fun closeBeforeStartAndAfterGatedLoadRejectsEveryLateAction() = runTest {
        val gate = CompletableDeferred<List<HostPin>>()
        val service = Service().apply { list = { withContext(NonCancellable) { gate.await() } } }
        val neverStarted = HostPinsState(alpha, service, this)
        neverStarted.close()
        runCurrent()
        assertTrue(service.loads.isEmpty())
        val owner = HostPinsState(alpha, service, this)
        runCurrent()
        owner.close()
        val closedState = owner.state.value
        owner.close()
        owner.reload()
        owner.updateHost(beta)
        owner.requestRemoval(first)
        owner.dismissRemoval()
        owner.confirmRemoval()
        gate.complete(listOf(first))
        runCurrent()
        assertEquals(closedState, owner.state.value)
        assertEquals(listOf(alpha), service.loads)
        assertTrue(service.removals.isEmpty())
    }

    @Test
    fun inlineCompletionObserverCanRetryWithoutLosingTheNewWorker() = runTest {
        val gate = CompletableDeferred<List<HostPin>>()
        val service =
            Service().apply {
                list = { if (loads.size == 1) throw IllegalStateException() else gate.await() }
            }
        val owner = HostPinsState(alpha, service, this)
        val observer =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                owner.state.collect { if (it is HostPinsUiState.Failed) owner.reload() }
            }
        runCurrent()
        assertEquals(listOf(alpha, alpha), service.loads)
        owner.reload()
        runCurrent()
        assertEquals(2, service.loads.size)
        gate.complete(listOf(first))
        runCurrent()
        assertEquals(HostPinsUiState.Ready(alpha, listOf(first)), owner.state.value)
        owner.close()
        observer.cancel()
    }

    @Test
    fun inlineRemovingObserverCanCloseBeforeAnyServiceMutationStarts() = runTest {
        val service = Service().apply { list = { listOf(first) } }
        val owner = HostPinsState(alpha, service, this)
        runCurrent()
        val observer =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                owner.state.collect {
                    if (it is HostPinsUiState.Ready && it.removing) owner.close()
                }
            }
        owner.requestRemoval(first)
        owner.confirmRemoval()
        runCurrent()
        assertTrue(service.removals.isEmpty())
        assertEquals(listOf(alpha), service.loads)
        observer.cancel()
    }

    private class Service : HostTrustService {
        val loads = mutableListOf<SavedHost>()
        val removals = mutableListOf<HostPin>()
        var list: suspend (SavedHost) -> List<HostPin> = { emptyList() }
        var remove: suspend (HostPin) -> Unit = {}

        override suspend fun listHostPins(host: SavedHost): List<HostPin> {
            loads += host
            return list(host)
        }

        override suspend fun removeHostPin(pin: HostPin) {
            removals += pin
            remove(pin)
        }

        override suspend fun acceptHostKey(contact: HostKeyFirstContact): Boolean =
            error("Unexpected trust acceptance")
    }
}
