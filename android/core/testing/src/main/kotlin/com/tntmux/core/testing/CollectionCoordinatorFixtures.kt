package com.tntmux.core.testing

import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.TmuxClientService
import com.tntmux.core.connections.toCore
import com.tntmux.core.data.CollectionRepository
import com.tntmux.core.data.HostRepository
import com.tntmux.core.data.PreferencesRepository
import com.tntmux.core.model.CollectionCodec
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.PreferencesCodec
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.sortedHosts
import com.tntmux.core.workspace.CollectionCoordinator
import com.tntmux.core.workspace.ExitBarrier
import com.tntmux.core.workspace.TerminalConnection
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalEngineFactory
import com.tntmux.core.workspace.TerminalListener
import com.tntmux.core.workspace.TerminalService
import com.tntmux.core.workspace.WorkspaceCoordinator
import com.tntmux.core.workspace.WorkspaceNetwork
import com.tntmux.ffi.SessionIdentity
import com.tntmux.ffi.SessionSnapshot
import com.tntmux.programs.Programs
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
fun session(id: ULong = 42u) =
    SessionSummary(id, "session", 2u, 0u, "now", identity, name = "session")

class CollectionFakeRepository(saved: SavedCollection = SavedCollection()) :
    FakeStore<SavedCollection>(saved, CollectionCodec::validate), CollectionRepository

class FakePreferencesRepository(saved: SavedPreferences = SavedPreferences()) :
    FakeStore<SavedPreferences>(saved, PreferencesCodec::validate), PreferencesRepository

open class FakeStore<T>(var saved: T, private val validate: (T) -> T) {
    var loads = 0
    var loadGate: CompletableDeferred<Unit>? = null
    var writeGate: CompletableDeferred<Unit>? = null
    var gateOnWrite = 1
    var writes = 0
    var loadFailure: Exception? = null
    var writeFailure: Exception? = null
    /** Fails a write whose result this matches (old, new). */
    var failWrite: ((T, T) -> Boolean)? = null

    suspend fun load(): T {
        ++loads
        loadGate?.let { withContext(NonCancellable) { it.await() } }
        loadFailure?.let { throw it }
        return saved
    }

    suspend fun update(transform: (T) -> T): T {
        ++writes
        if (writes == gateOnWrite) writeGate?.let { withContext(NonCancellable) { it.await() } }
        writeFailure?.let { throw it }
        val next = validate(transform(saved))
        if (failWrite?.invoke(saved, next) == true) throw IOException("disk full")
        saved = next
        return saved
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CollectionFixture(
    private val scope: TestScope,
    initial: SavedCollection = SavedCollection(),
    useDefaultIds: Boolean = false,
) {
    val dispatcher = StandardTestDispatcher(scope.testScheduler)
    val repo = CollectionFakeRepository(initial)
    val preferences = FakePreferencesRepository()
    val catalog = MutableStateFlow(HostCatalog(hosts = listOf(host())))
    var hostGate: CompletableDeferred<Unit>? = null
    var hostFailure: Exception? = null
    var hostReplaceFailure: Exception? = null
    var hostReplaceWrites = 0
    val hosts =
        object : HostRepository {
            override val catalog = this@CollectionFixture.catalog

            override suspend fun snapshot(): HostCatalog {
                hostGate?.await()
                hostFailure?.let { throw it }
                return catalog.value
            }

            override suspend fun upsert(host: SavedHost) {
                catalog.value = HostCatalog(hosts = listOf(host))
            }

            override suspend fun delete(id: String) {
                catalog.value = HostCatalog()
            }

            override suspend fun setFavorite(id: String, favorite: Boolean) = Unit

            override suspend fun replaceAll(hosts: List<SavedHost>) {
                ++hostReplaceWrites
                hostReplaceFailure?.let { throw it }
                catalog.value = HostCatalog(hosts = sortedHosts(hosts))
            }
        }
    val raw = FakeTerminalService()
    var hostChecks = 0
    var checkGate: CompletableDeferred<Unit>? = null
    var startFailure: Exception? = null
    var seed: (ULong) -> SessionSnapshot = { id ->
        snapshot()
            .copy(
                sessionId = id,
                identity = identity.toCore(),
                windows =
                    snapshot().windows.map { window ->
                        if (id == 43uL)
                            window.copy(id = 3u, panes = window.panes.map { it.copy(id = 8u) })
                        else window
                    },
            )
    }
    val service =
        object : TerminalService by raw {
            override suspend fun checkHost(host: SavedHost) {
                ++hostChecks
                checkGate?.await()
            }

            override suspend fun openChecked(
                host: SavedHost,
                sessionId: ULong,
                expected: SessionIdentity?,
                listener: TerminalListener,
            ): TerminalConnection {
                raw.connections += FakeConnection(seed(sessionId))
                return raw.openChecked(host, sessionId, expected, listener)
            }
        }
    // Model contracts exercise admitted tiles as presented when foregrounded;
    // lifecycle tests can still park all of them through owner.backgrounded().
    private val presentation = Any()
    private val exitBarrier = ExitBarrier()
    val workspace =
        WorkspaceCoordinator(
            service,
            scope.backgroundScope,
            startService = { epoch -> workspaceReady(epoch) },
            network = WorkspaceNetwork { AutoCloseable {} },
            hostCatalog = catalog,
            monotonicMillis = { scope.testScheduler.currentTime },
            energy = NoWorkspaceEnergy,
            exitBarrier = exitBarrier,
            createController = { host, id, target, owner, energy, terminal, tasks ->
                TerminalController(
                        host,
                        id,
                        target,
                        owner,
                        energy,
                        terminal,
                        TerminalEngineFactory { FakeTerminalEngine() },
                        Programs.all,
                        tasks,
                        dispatcher,
                        detachDispatcher = dispatcher,
                        freshLiveReporter = {},
                    )
                    .also { it.showPresentation(presentation) }
            },
        )

    private fun workspaceReady(epoch: Long) {
        startFailure?.let { throw it }
        workspace.serviceStarted(epoch)
    }

    var clientSizes = TmuxClientService { _, _ -> emptyList() }
    private val clients = TmuxClientService { host, identity ->
        clientSizes.clientSizes(host, identity)
    }
    var sessionList: (SavedHost) -> List<SessionSummary> = { emptyList() }
    private val sessions = SessionService { host -> sessionList(host) }
    var retainedHostIds: MutableList<Set<String>>? = null
    var retainHostsFailure: Exception? = null
    val owner =
        if (useDefaultIds)
            CollectionCoordinator(
                repo,
                preferences,
                hosts,
                workspace,
                scope.backgroundScope,
                exitBarrier,
                clients = clients,
                sessions = sessions,
                onReplaceHostsRetained = { ids ->
                    retainedHostIds?.add(ids)
                    retainHostsFailure?.let { throw it }
                },
            )
        else
            CollectionCoordinator(
                repo,
                preferences,
                hosts,
                workspace,
                scope.backgroundScope,
                exitBarrier,
                newId = { "tile-${repo.writes}" },
                clients = clients,
                sessions = sessions,
            )

    fun finish() {
        owner.exit()
        scope.testScheduler.runCurrent()
    }
}
