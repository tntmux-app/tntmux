package com.tntmux.core.testing

import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedHost
import com.tntmux.core.workspace.ExitBarrier
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalEngineFactory
import com.tntmux.core.workspace.TerminalService
import com.tntmux.core.workspace.TileEnergy
import com.tntmux.core.workspace.TileOwner
import com.tntmux.core.workspace.TileTarget
import com.tntmux.core.workspace.WorkspaceCoordinator
import com.tntmux.core.workspace.WorkspaceNetwork
import com.tntmux.ffi.SessionIdentity
import com.tntmux.programs.Programs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher

/**
 * A workspace that hears of no network change and counts no energy, with [hostCatalog]'s hosts.
 * Pass its [exitBarrier] to a collection built over it, too.
 */
fun testWorkspace(
    service: TerminalService,
    scope: CoroutineScope,
    startService: (Long) -> Unit,
    hostCatalog: Flow<HostCatalog> = emptyFlow(),
    exitBarrier: ExitBarrier = ExitBarrier(),
    createController:
        (
            SavedHost,
            ULong,
            TileTarget,
            TileOwner,
            TileEnergy,
            TerminalService,
            CoroutineScope,
        ) -> TerminalController,
) =
    WorkspaceCoordinator(
        service,
        scope,
        startService,
        network = WorkspaceNetwork { AutoCloseable {} },
        hostCatalog = hostCatalog,
        energy = NoWorkspaceEnergy,
        exitBarrier = exitBarrier,
        createController = createController,
    )

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceFixture(
    private val scope: kotlinx.coroutines.test.TestScope,
    wrapService: (FakeTerminalService) -> TerminalService = { it },
) {
    val raw = FakeTerminalService()
    val starts = mutableListOf<Long>()
    val engines = mutableListOf<FakeTerminalEngine>()
    var startFailure: Exception? = null
    private val dispatcher = StandardTestDispatcher(scope.testScheduler)
    private val presentation = Any()
    val owner =
        testWorkspace(
            wrapService(raw),
            scope.backgroundScope,
            { epoch ->
                startFailure?.let { throw it }
                starts += epoch
            },
        ) { h, id, target, tileOwner, energy, service, tasks ->
            val engine = FakeTerminalEngine().also(engines::add)
            TerminalController(
                    h,
                    id,
                    target,
                    tileOwner,
                    energy,
                    service,
                    TerminalEngineFactory { input ->
                        engine.onInput = input
                        engine
                    },
                    Programs.all,
                    tasks,
                    dispatcher,
                    detachDispatcher = dispatcher,
                )
                .also {
                    it.showPresentation(presentation)
                }
        }

    init {
        owner.uiForegrounded()
    }

    fun ready() {
        check(owner.serviceStarted(owner.state.value.epoch))
        scope.testScheduler.runCurrent()
    }

    fun finish() {
        owner.disconnectAll()
        scope.testScheduler.runCurrent()
    }
}

/**
 * Opens [sessionId] on [host] through [WorkspaceCoordinator.open], the collection's admission, as a
 * session with no saved tile: no window, pane, tile id, or grid, and programs recognized. Its
 * [identity] is by default the one that [FakeTerminalService]'s connections carry.
 */
fun WorkspaceCoordinator.openSession(
    host: SavedHost,
    sessionId: ULong,
    identity: SessionIdentity = checkNotNull(snapshot().identity),
): TerminalController =
    open(
        host,
        sessionId,
        identity,
        null,
        null,
        null,
        null,
        recognizesPrograms = { true },
        commitGrid = {},
    )
