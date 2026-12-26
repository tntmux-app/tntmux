package com.tntmux

import android.Manifest
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.children
import androidx.core.view.descendants
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.TmuxClientService
import com.tntmux.core.data.HostRepository
import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SavedKeyBinding
import com.tntmux.core.model.CollectionCodec
import com.tntmux.core.model.CollectionDocument
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.PreferencesCodec
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.CollectionFakeRepository
import com.tntmux.core.testing.CollectionFixture
import com.tntmux.core.testing.FakeEnergyPlatform
import com.tntmux.core.testing.FakePreferencesRepository
import com.tntmux.core.testing.FakeTerminalEngine
import com.tntmux.core.testing.FakeTerminalService
import com.tntmux.core.testing.NoSignIns
import com.tntmux.core.testing.NoWorkspaceEnergy
import com.tntmux.core.testing.WorkspaceComposeHostTest.PickerTargets
import com.tntmux.core.testing.host
import com.tntmux.core.testing.openSession
import com.tntmux.core.testing.testWorkspace
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.core.testing.twoTileKeys
import com.tntmux.core.tmux.FfiTerminalService
import com.tntmux.core.workspace.CollectionCoordinator
import com.tntmux.core.workspace.ExitBarrier
import com.tntmux.core.workspace.NetworkHint
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalEngineFactory
import com.tntmux.core.workspace.TerminalService
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.TileReconnector
import com.tntmux.core.workspace.WorkspaceCoordinator
import com.tntmux.core.workspace.WorkspaceKey
import com.tntmux.core.workspace.WorkspacePhase
import com.tntmux.core.workspace.WorkspaceState
import com.tntmux.core.workspace.run
import com.tntmux.feature.desktop.DesktopView
import com.tntmux.feature.desktop.TilePicker
import com.tntmux.feature.desktop.TileRates
import com.tntmux.feature.hosts.HostsViewModel
import com.tntmux.feature.keys.SshKeysViewModel
import com.tntmux.feature.sessions.SessionListViewModel
import com.tntmux.programs.Programs
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = WorkspaceTestApplication::class)
@LooperMode(LooperMode.Mode.PAUSED)
class WorkspaceServiceTest {
    private val testApp: WorkspaceTestApplication
        get() = RuntimeEnvironment.getApplication() as WorkspaceTestApplication

    /** The parent of the graphs this test builds, whose work ends with the test. */
    private val graphs = Job()

    @After
    fun endGraphs() {
        graphs.cancel()
        // Drain any Compose Choreographer/trampoline callbacks queued by MainActivity tests before
        // Robolectric resets the looper, so `AndroidUiDispatcher.Main` does not keep a stale
        // scheduledFrameDispatch flag across tests.
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32))
    }

    @Test
    fun notificationReportsActualCountAndNeverMisrepresentsFailedOrPendingExitAsLive() {
        val resources = RuntimeEnvironment.getApplication().resources
        val sessions = listOf(WorkspaceKey("one", 1u), WorkspaceKey("two", 2u))
        assertEquals(
            "1 open SSH session",
            resources.workspaceNotificationText(
                WorkspaceState(phase = WorkspacePhase.RUNNING, sessions = sessions.take(1)),
            ),
        )
        for (phase in listOf(WorkspacePhase.STARTING, WorkspacePhase.RUNNING)) {
            assertEquals(
                "2 open SSH sessions",
                resources.workspaceNotificationText(
                    WorkspaceState(phase = phase, sessions = sessions),
                ),
            )
        }
        assertEquals(
            "Disconnecting…",
            resources.workspaceNotificationText(WorkspaceState(phase = WorkspacePhase.STOPPING)),
        )
        assertEquals(
            "Cleanup failed — retry Exit",
            resources.workspaceNotificationText(WorkspaceState(phase = WorkspacePhase.FAILED)),
        )
    }

    @Test
    fun nullRestartPromotesBeforeReadAndRestoresHiddenOwnersWithoutAnotherStart() {
        val tasks = kotlinx.coroutines.test.TestScope()
        val f = CollectionFixture(tasks, twoTileCollection())
        f.repo.loadGate = kotlinx.coroutines.CompletableDeferred()
        f.startFailure = IllegalStateException("must reuse promoted service")
        val controller = restartingService(f)
        try {
            val service = controller.get()
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 1))
            assertEquals("Restoring SSH workspace…", foregroundText(service))
            val shown =
                shadowOf(
                        RuntimeEnvironment.getApplication()
                            .getSystemService(NotificationManager::class.java),
                    )
                    .getNotification(WorkspaceService.NOTIFICATION_ID)
            assertEquals(
                "Restoring SSH workspace…",
                shown.extras.getString(android.app.Notification.EXTRA_TEXT),
            )
            // The status bar shows TNTmux's own mark, not a borrowed system icon.
            assertEquals(R.drawable.ic_stat_tntmux, shown.smallIcon.resId)
            tasks.testScheduler.runCurrent()
            assertEquals(1, f.repo.loads)
            assertEquals(0, f.raw.openCalls)
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 2))
            f.repo.loadGate!!.complete(Unit)
            tasks.testScheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(WorkspacePhase.RUNNING, f.workspace.state.value.phase)
            assertEquals(1, f.repo.loads)
            assertEquals(twoTileKeys(), f.workspace.state.value.sessions)
            revealRestoredOwners(f, tasks)
            assertEquals(2, f.raw.openCalls)
            service.onStartCommand(null, 0, 3)
            f.owner.foregroundEntry()
            tasks.testScheduler.runCurrent()
            assertEquals(2, f.raw.openCalls)
            assertFalse(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
            tasks.testScheduler.runCurrent()
            tasks.backgroundScope.cancel()
        }
    }

    @Test
    fun priorProcessStartRestoresButSameProcessStaleStartDoesNot() {
        val tasks = kotlinx.coroutines.test.TestScope()
        val f = CollectionFixture(tasks, twoTileCollection())
        val controller = restartingService(f)
        try {
            val service = controller.get()
            val app = RuntimeEnvironment.getApplication()
            WorkspaceService.start(app, 999L)
            val stale = shadowOf(app).nextStartedService
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(stale, 0, 1))
            tasks.testScheduler.runCurrent()
            assertEquals(0, f.repo.loads)
            stale.putExtra(WorkspaceService.EXTRA_PROCESS, "previous-process")
            assertEquals(Service.START_STICKY, service.onStartCommand(stale, 0, 2))
            tasks.testScheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(WorkspacePhase.RUNNING, f.workspace.state.value.phase)
            revealRestoredOwners(f, tasks)
            assertEquals(2, f.raw.openCalls)
        } finally {
            controller.destroy()
            tasks.testScheduler.runCurrent()
            tasks.backgroundScope.cancel()
        }
    }

    @Test
    fun restartWithDisabledEmptyOrUnreadableCollectionStopsWithoutSsh() {
        for (mode in 0..2) {
            val tasks = kotlinx.coroutines.test.TestScope()
            val f =
                CollectionFixture(
                    tasks,
                    if (mode == 0) SavedCollection()
                    else twoTileCollection().copy(autoResume = mode == 2),
                )
            if (mode == 2) f.repo.loadFailure = java.io.IOException("corrupt collection")
            val controller = restartingService(f)
            try {
                val service = controller.get()
                service.onStartCommand(null, 0, 1)
                tasks.testScheduler.runCurrent()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(0, f.raw.openCalls)
                assertEquals(0, f.repo.writes)
                assertTrue(shadowOf(service).isStoppedBySelf)
                assertNull(
                    shadowOf(
                            RuntimeEnvironment.getApplication()
                                .getSystemService(NotificationManager::class.java),
                        )
                        .getNotification(WorkspaceService.NOTIFICATION_ID),
                )
                if (mode == 2) assertNotNull(f.owner.state.value.error)
            } finally {
                controller.destroy()
                tasks.testScheduler.runCurrent()
                tasks.backgroundScope.cancel()
            }
        }
    }

    @Test
    fun restartPromotionFailureDoesNotReadStorageOrOpenSsh() {
        val tasks = kotlinx.coroutines.test.TestScope()
        val f = CollectionFixture(tasks, twoTileCollection())
        val controller = restartingService(f)
        try {
            val service = controller.get()
            shadowOf(service)
                .setThrowInStartForeground(
                    IllegalStateException("foreground permission unavailable"),
                )
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
            tasks.testScheduler.runCurrent()
            assertEquals(0, f.repo.loads)
            assertEquals(0, f.raw.openCalls)
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
            tasks.backgroundScope.cancel()
        }
    }

    @Test
    fun exitDuringRestartReadKeepsDrainOwnershipAndNeverReopens() {
        val tasks = kotlinx.coroutines.test.TestScope()
        val f = CollectionFixture(tasks, twoTileCollection())
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        f.repo.loadGate = gate
        val controller = restartingService(f)
        try {
            val service = controller.get()
            service.onStartCommand(null, 0, 1)
            tasks.testScheduler.runCurrent()
            assertEquals(
                Service.START_NOT_STICKY,
                service.onStartCommand(Intent(WorkspaceService.ACTION_EXIT), 0, 2),
            )
            tasks.testScheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(WorkspacePhase.STOPPING, f.workspace.state.value.phase)
            assertFalse(shadowOf(service).isStoppedBySelf)
            gate.complete(Unit)
            tasks.testScheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(f.repo.saved.autoResume)
            assertEquals(WorkspacePhase.IDLE, f.workspace.state.value.phase)
            assertEquals(0, f.raw.openCalls)
            assertTrue(shadowOf(service).isStoppedBySelf)
            service.onStartCommand(null, 0, 3)
            tasks.testScheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, f.raw.openCalls)
        } finally {
            controller.destroy()
            tasks.testScheduler.runCurrent()
            tasks.backgroundScope.cancel()
        }
    }

    @Test
    fun serviceDestructionDuringReadRevokesRestorationWithoutCancellingSharedLoad() {
        val tasks = kotlinx.coroutines.test.TestScope()
        val f = CollectionFixture(tasks, twoTileCollection())
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        f.repo.loadGate = gate
        val controller = restartingService(f)
        try {
            controller.get().onStartCommand(null, 0, 1)
            tasks.testScheduler.runCurrent()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
            tasks.testScheduler.runCurrent()
            gate.complete(Unit)
            tasks.testScheduler.runCurrent()
            assertEquals(0, f.raw.openCalls)
            assertNotNull(f.owner.state.value.saved)
        } finally {
            tasks.backgroundScope.cancel()
        }
    }

    @Test
    fun intermediateIdleAfterPoolCleanupDoesNotStopTheRestoringService() {
        for (hostFailure in
            listOf(null, java.io.IOException("host read failed after drain"))) for (suspendHost in
            listOf(false, true)) {
            val tasks = kotlinx.coroutines.test.TestScope()
            val f = CollectionFixture(tasks, twoTileCollection())
            val read = kotlinx.coroutines.CompletableDeferred<Unit>()
            f.repo.loadGate = read
            val drain = kotlinx.coroutines.CompletableDeferred<Unit>()
            f.raw.suspendGate = drain
            f.startFailure = IllegalStateException("must retain already-promoted owner")
            val controller = restartingService(f)
            try {
                val service = controller.get()
                service.onStartCommand(null, 0, 1)
                tasks.testScheduler.runCurrent()
                f.workspace.uiBackgrounded()
                tasks.testScheduler.runCurrent()
                read.complete(Unit)
                tasks.testScheduler.runCurrent()
                assertEquals(WorkspacePhase.STOPPING, f.workspace.state.value.phase)
                f.hostFailure = hostFailure
                val hostRead = kotlinx.coroutines.CompletableDeferred<Unit>()
                if (suspendHost) f.hostGate = hostRead
                drain.complete(Unit)
                tasks.testScheduler.runCurrent()
                shadowOf(Looper.getMainLooper()).idle()
                if (suspendHost) {
                    assertEquals(
                        "Restoration cannot open before host lookup completes",
                        0,
                        f.raw.openCalls,
                    )
                    assertTrue(
                        "Restoration cannot admit targets before host lookup completes",
                        f.workspace.state.value.sessions.isEmpty(),
                    )
                    assertFalse(
                        "An idle gap must not stop pending restoration",
                        shadowOf(service).isStoppedBySelf,
                    )
                    hostRead.complete(Unit)
                    tasks.testScheduler.runCurrent()
                    shadowOf(Looper.getMainLooper()).idle()
                }
                if (hostFailure == null) {
                    assertEquals(WorkspacePhase.RUNNING, f.workspace.state.value.phase)
                    revealRestoredOwners(f, tasks)
                    assertEquals(2, f.raw.openCalls)
                    assertFalse(shadowOf(service).isStoppedBySelf)
                } else {
                    assertEquals(0, f.raw.openCalls)
                    assertEquals(0, f.hostChecks)
                    assertNotNull(f.owner.state.value.error)
                    assertTrue(shadowOf(service).isStoppedBySelf)
                }
            } finally {
                controller.destroy()
                tasks.testScheduler.runCurrent()
                tasks.backgroundScope.cancel()
            }
        }
    }

    @Test
    fun restartArrivingDuringIdleCleanupStillRestoresButNotDuringExit() {
        val tasks = kotlinx.coroutines.test.TestScope()
        val f = CollectionFixture(tasks, twoTileCollection())
        val drain = kotlinx.coroutines.CompletableDeferred<Unit>()
        f.raw.suspendGate = drain
        f.workspace.uiBackgrounded()
        tasks.testScheduler.runCurrent()
        val controller = restartingService(f)
        try {
            val service = controller.get()
            assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 1))
            tasks.testScheduler.runCurrent()
            assertEquals(0, f.raw.openCalls)
            drain.complete(Unit)
            tasks.testScheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            revealRestoredOwners(f, tasks)
            assertEquals(2, f.raw.openCalls)
            val closing = kotlinx.coroutines.CompletableDeferred<Unit>()
            f.raw.suspendGate = closing
            f.owner.exit()
            tasks.testScheduler.runCurrent()
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 2))
            tasks.testScheduler.runCurrent()
            assertEquals(2, f.raw.openCalls)
            closing.complete(Unit)
            tasks.testScheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(f.repo.saved.autoResume)
            assertEquals(WorkspacePhase.IDLE, f.workspace.state.value.phase)
        } finally {
            controller.destroy()
            tasks.testScheduler.runCurrent()
            tasks.backgroundScope.cancel()
        }
    }

    private fun restartingService(
        f: CollectionFixture,
        energy: com.tntmux.diagnostics.EnergyRecorder? = null,
        tileRates: TileRates = TileRates(),
    ): org.robolectric.android.controller.ServiceController<WorkspaceService> {
        testApp.serviceGraph = serviceGraph(f.workspace, f.owner, energy, tileRates)
        return Robolectric.buildService(WorkspaceService::class.java).create()
    }

    /**
     * A service graph of a test's own [owner] and [persistent] collection, which some tests never
     * read, and its [recorder] of the service's energy.
     */
    private fun serviceGraph(
        owner: WorkspaceCoordinator,
        persistent: CollectionCoordinator? = null,
        recorder: com.tntmux.diagnostics.EnergyRecorder? = null,
        rates: TileRates = TileRates(),
    ): WorkspaceServiceGraph =
        object : WorkspaceServiceGraph {
            override val tileRates = rates
            override val workspace = owner
            override val collection
                get() = checkNotNull(persistent)

            override val energy by lazy {
                recorder
                    ?: com.tntmux.diagnostics.EnergyRecorder(
                        com.tntmux.diagnostics.EnergyStore(
                            java.io.File(testApp.cacheDir, "energy-test/energy.json"),
                        ),
                        FakeEnergyPlatform(),
                        { null },
                        { it.run() },
                    )
            }
        }

    private fun revealRestoredOwners(
        f: CollectionFixture,
        tasks: kotlinx.coroutines.test.TestScope,
    ) {
        // A promoted background service restores ownership, not network activity. CollectionFixture
        // already models
        // each tile's presentation, so foregrounding it exercises the live-session and cleanup
        // contracts.
        assertEquals("Hidden restoration must not open SSH", 0, f.raw.openCalls)
        assertEquals("Hidden restoration must not probe hosts", 0, f.hostChecks)
        val owners =
            f.workspace.state.value.sessions.associateWith {
                checkNotNull(f.workspace.controller(it))
            }
        assertFalse(owners.isEmpty())
        assertTrue(owners.values.none { it.state.value is TerminalUiState.Live })
        f.owner.foregroundEntry(deliberate = false)
        tasks.testScheduler.runCurrent()
        assertEquals(owners.keys.toList(), f.workspace.state.value.sessions)
        owners.forEach { (key, controller) ->
            assertSame(
                "Reveal must reuse the service-restored owner",
                controller,
                f.workspace.controller(key),
            )
            assertTrue(controller.state.value is TerminalUiState.Live)
            val tile =
                f.repo.saved.tiles.single {
                    WorkspaceKey(it.hostId, it.sessionId, it.windowId, it.id) == key
                }
            assertEquals(tile.windowId, controller.binding.value?.windowId)
        }
    }

    @Config(application = TntmuxApplication::class)
    @Test
    fun theApplicationKeepsOneGraphAndInstallsTheLoggerAndTheFactoriesBuildOnlyTheirOwnModels() {
        val app = RuntimeEnvironment.getApplication() as TntmuxApplication
        val previousLogger = com.tntmux.terminal.termlib.TerminalDiagnostics.logger
        try {
            com.tntmux.terminal.termlib.TerminalDiagnostics.logger = null
            val services = app.graph
            assertSame(
                com.tntmux.diagnostics.SupportDiagnostics,
                com.tntmux.terminal.termlib.TerminalDiagnostics.logger,
            )
            assertSame(services, app.graph)
            assertSame("the service reads the activity's graph", services, app.serviceGraph)
            val hostsFactory = hostsViewModelFactory(services)
            val keysFactory = sshKeysViewModelFactory(services)
            val unsupported =
                listOf(
                    hostsFactory to SessionListViewModel::class,
                    hostsFactory to SshKeysViewModel::class,
                    keysFactory to HostsViewModel::class,
                )
            for ((factory, model) in unsupported) {
                val error =
                    assertThrows(IllegalArgumentException::class.java) {
                        factory.create(model, CreationExtras.Empty)
                    }
                assertTrue(
                    error.message,
                    error.message.orEmpty().contains(checkNotNull(model.qualifiedName)),
                )
            }
            val store = ViewModelStore()
            val built =
                listOf(
                    hostsFactory.create(HostsViewModel::class, CreationExtras.Empty),
                    keysFactory.create(SshKeysViewModel::class, CreationExtras.Empty),
                )
            built.forEachIndexed { index, model -> store.put("model $index", model) }
            val scopes = built.map { it.viewModelScope }
            for (scope in scopes) {
                assertTrue(scope.isActive)
                assertEquals(
                    "each view model's work runs on the main thread, as the screens read it",
                    Dispatchers.Main.immediate,
                    scope.coroutineContext[ContinuationInterceptor],
                )
            }
            store.clear()
            assertTrue("clearing each view model ends its scope", scopes.none { it.isActive })
        } finally {
            com.tntmux.terminal.termlib.TerminalDiagnostics.logger = previousLogger
        }
    }

    @Test
    fun theSessionListFactoryBuildsOnlySessionLists() {
        // The graph's session service needs a core, so this graph has a fake one.
        val factory = sessionListViewModelFactory(seededCollectionServices(), host())
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                factory.create(HostsViewModel::class, CreationExtras.Empty)
            }
        assertEquals("Unsupported ViewModel ${HostsViewModel::class.qualifiedName}", error.message)
    }

    @Test
    fun productionServiceUsesApplicationCollectionAndHonorsDurableExitOnColdRestart() {
        val app = RuntimeEnvironment.getApplication()
        val services = seededCollectionServices()
        val file = app.filesDir.resolve("datastore/collection.json")
        file.writeBytes(
            CollectionCodec.encode(
                CollectionDocument.decode(file.readBytes()).layout.copy(autoResume = false),
            ),
        )
        testApp.use(services)
        val controller = Robolectric.buildService(WorkspaceService::class.java).create()
        try {
            controller.get().onStartCommand(null, 0, 1)
            awaitCollection {
                services.collection.state.value.saved != null &&
                    shadowOf(controller.get()).isStoppedBySelf
            }
            assertFalse(services.collection.state.value.saved!!.autoResume)
            assertEquals(
                listOf("saved"),
                services.collection.state.value.saved!!.tiles.map { it.id },
            )
            assertTrue(services.workspace.state.value.sessions.isEmpty())
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun aNewProcesssFirstCommandCanBeTheNotificationsExitAndItStaysDurable() {
        val app = RuntimeEnvironment.getApplication()
        val services = seededCollectionServices()
        testApp.use(services)
        val controller = Robolectric.buildService(WorkspaceService::class.java).create()
        try {
            // The notification's Exit, racing a process death, reaches a new process before
            // anything else has built the collection.
            controller.get().onStartCommand(Intent(WorkspaceService.ACTION_EXIT), 0, 1)
            awaitCollection { services.collection.exits.value == 1L }
            val file = app.filesDir.resolve("datastore/collection.json")
            assertFalse(CollectionDocument.decode(file.readBytes()).layout.autoResume)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun staleServiceDestructionCannotDisconnectItsPromotedReplacement() {
        val tasks = kotlinx.coroutines.test.TestScope()
        val f = CollectionFixture(tasks, twoTileCollection())
        val old = restartingService(f)
        var replacement: org.robolectric.android.controller.ServiceController<WorkspaceService>? =
            null
        try {
            old.get().onStartCommand(null, 0, 1)
            tasks.testScheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            // Keep live handles present before replacing the service, so the
            // stale-destruction assertion still proves they cannot be detached.
            revealRestoredOwners(f, tasks)
            replacement = restartingService(f)
            replacement.get().onStartCommand(null, 0, 1)
            old.destroy()
            tasks.testScheduler.runCurrent()
            assertEquals(WorkspacePhase.RUNNING, f.workspace.state.value.phase)
            assertEquals(2, f.raw.openCalls)
            assertEquals(listOf(0, 0), f.raw.connections.map { it.detaches })
            replacement.destroy()
            replacement = null
            tasks.testScheduler.runCurrent()
            assertEquals(WorkspacePhase.IDLE, f.workspace.state.value.phase)
            assertEquals(listOf(1, 1), f.raw.connections.map { it.detaches })
        } finally {
            replacement?.destroy()
            tasks.testScheduler.runCurrent()
            tasks.backgroundScope.cancel()
        }
    }

    @Test
    fun stoppedNotificationActivityClassifiesNewDeliberateIntentOnlyAfterDelivery() {
        val app = RuntimeEnvironment.getApplication()
        val services = seededCollectionServices()
        testApp.use(services)
        val activity =
            Robolectric.buildActivity(
                    MainActivity::class.java,
                    Intent(app, MainActivity::class.java).setAction(WorkspaceService.ACTION_OPEN),
                )
                .setup()
        try {
            awaitCollection { services.collection.state.value.saved != null }
            assertTrue(services.workspace.state.value.sessions.isEmpty())
            activity.pause().stop().restart().start()
            assertTrue(
                "old notification intent must not resume",
                services.workspace.state.value.sessions.isEmpty(),
            )
            activity.newIntent(
                Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN),
            )
            assertTrue(
                "intent delivery alone must not connect",
                services.workspace.state.value.sessions.isEmpty(),
            )
            activity.resume()
            awaitCollection { services.workspace.state.value.sessions.size == 1 }
            val owned = services.workspace.state.value.sessions.single()
            assertEquals(WorkspaceKey(host().id, 42u, 2u, "saved"), owned)
            val request = shadowOf(app).nextStartedService
            assertEquals(WorkspaceService.ACTION_START, request.action)
            activity
                .pause()
                .stop()
                .restart()
                .start()
                .newIntent(
                    Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN),
                )
                .resume()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(owned), services.workspace.state.value.sessions)
            assertNull(
                "repeat deliberate entry must not start another owner",
                shadowOf(app).nextStartedService,
            )
        } finally {
            activity.pause().stop().destroy()
            services.collection.exit()
            awaitCollection { !services.collection.state.value.exiting }
        }
    }

    @Test
    fun aRequestedSoftKeyboardSurvivesTheActivitysRecreation() {
        val app = RuntimeEnvironment.getApplication()
        val services = seededCollectionServices(fullscreen = "saved")
        testApp.use(services)
        val restored =
            android.os.Bundle().apply {
                putBoolean(SOFT_KEYBOARD, true)
                putBundle(FULLSCREEN_SCALES, android.os.Bundle().apply { putFloat("saved", 2f) })
            }
        val activity =
            Robolectric.buildActivity(
                    MainActivity::class.java,
                    Intent(app, MainActivity::class.java),
                )
                .setup(restored)
        fun desktop() =
            (activity.get().findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
                    as android.view.ViewGroup)
                .getChildAt(0) as com.tntmux.feature.desktop.DesktopView
        try {
            assertTrue("restored", desktop().softKeyboardRequested)
            assertTrue(
                "and saved again",
                android.os
                    .Bundle()
                    .also { activity.saveInstanceState(it) }
                    .getBoolean(SOFT_KEYBOARD),
            )
            desktop().softKeyboardRequested = false
            assertFalse(
                android.os
                    .Bundle()
                    .also { activity.saveInstanceState(it) }
                    .getBoolean(SOFT_KEYBOARD),
            )
            // So do fullscreen's pinch scales, one per tile: the workspace restores them with
            // fullscreen after process
            // death.
            awaitCollection { services.collection.state.value.saved != null }
            assertEquals(mapOf("saved" to 2f), services.collection.state.value.fullscreenScales)
            services.collection.restoreFullscreenScales(mapOf("saved" to 3f))
            assertEquals(
                "a loaded workspace keeps its own",
                mapOf("saved" to 2f),
                services.collection.state.value.fullscreenScales,
            )
            android.os
                .Bundle()
                .also { activity.saveInstanceState(it) }
                .getBundle(FULLSCREEN_SCALES)!!
                .let { saved ->
                    assertEquals(setOf("saved"), saved.keySet())
                    assertEquals(2f, saved.getFloat("saved"), 0f)
                }
            // Leaving fullscreen ends them.
            services.collection.fullscreen(null)
            awaitCollection { services.collection.state.value.fullscreenScales.isEmpty() }
            assertFalse(
                android.os
                    .Bundle()
                    .also { activity.saveInstanceState(it) }
                    .containsKey(FULLSCREEN_SCALES),
            )
            // An older Bundle never brings them back to a loaded workspace, even one with none.
            services.collection.restoreFullscreenScales(mapOf("saved" to 2f))
            assertEquals(
                emptyMap<String, Float>(),
                services.collection.state.value.fullscreenScales,
            )
        } finally {
            activity.pause().stop().destroy()
            services.collection.exit()
            awaitCollection { !services.collection.state.value.exiting }
        }
    }

    @Test
    fun theWindowAndItsBarsFollowTheSystemsDarkTheme() {
        // A change of theme recreates the activity. Its window background is then Material 3's dark
        // surface, and its
        // bars' icons turn light.
        val app = RuntimeEnvironment.getApplication()
        val services = seededCollectionServices()
        testApp.use(services)
        var activity =
            Robolectric.buildActivity(
                    MainActivity::class.java,
                    Intent(app, MainActivity::class.java),
                )
                .setup()
        fun look() =
            activity.get().window.let { window ->
                (window.decorView.background as android.graphics.drawable.ColorDrawable).color to
                    androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
                        .isAppearanceLightStatusBars
            }
        fun desktopColors(): List<Int> {
            val decor = activity.get().window.decorView as ViewGroup
            val desktop = decor.descendants.filterIsInstance<DesktopView>().single()
            val keys = desktop.children.single { it.contentDescription == "Extra keys" }
            val alerts =
                desktop.children.filterIsInstance<ViewGroup>().single {
                    it !== keys &&
                        it.childCount == 2 &&
                        it.children.all { child -> child is TextView }
                }
            fun color(view: View) = (view.background as ColorDrawable).color
            return listOf(color(keys), color(alerts.getChildAt(0)), color(alerts.getChildAt(1)))
        }
        fun expected(scheme: androidx.compose.material3.ColorScheme) =
            listOf(scheme.surfaceContainerHigh, scheme.errorContainer, scheme.surface).map {
                it.toArgb()
            }
        try {
            val light = androidx.compose.material3.lightColorScheme()
            assertEquals(light.surface.toArgb() to true, look())
            assertEquals(expected(light), desktopColors())
            RuntimeEnvironment.setQualifiers("+night")
            activity = activity.recreate()
            val dark = androidx.compose.material3.darkColorScheme()
            assertEquals(dark.surface.toArgb() to false, look())
            assertEquals(expected(dark), desktopColors())
        } finally {
            RuntimeEnvironment.setQualifiers("+notnight")
            activity.pause().stop().destroy()
            services.collection.exit()
            awaitCollection { !services.collection.state.value.exiting }
        }
    }

    @Test
    fun aHardwareShortcutRunsItsActionBeforeAnyViewTakesItsKey() {
        // Ctrl+K bound to the keyboard action. Its press toggles the soft keyboard's request once,
        // its repeat and
        // release go nowhere, and other keys go on to the views. A hidden desktop leaves keys
        // alone.
        val app = RuntimeEnvironment.getApplication()
        val services =
            seededCollectionServices(
                keyBindings =
                    listOf(
                        SavedKeyBinding(android.view.KeyEvent.KEYCODE_K, SHORTCUT_CTRL, "keyboard"),
                    ),
            )
        testApp.use(services)
        val activity =
            Robolectric.buildActivity(
                    MainActivity::class.java,
                    Intent(app, MainActivity::class.java),
                )
                .setup()
        fun desktop() =
            (activity.get().findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
                    as android.view.ViewGroup)
                .getChildAt(0) as com.tntmux.feature.desktop.DesktopView
        fun key(action: Int, code: Int, meta: Int, repeat: Int = 0) =
            activity.get().dispatchKeyEvent(android.view.KeyEvent(0, 0, action, code, repeat, meta))
        val down = android.view.KeyEvent.ACTION_DOWN
        val k = android.view.KeyEvent.KEYCODE_K
        val ctrl = android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_CTRL_LEFT_ON
        try {
            awaitCollection { services.collection.state.value.saved != null }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
            assertTrue("shown", desktop().shown)
            val requested = desktop().softKeyboardRequested
            assertTrue(key(down, k, ctrl))
            assertEquals(!requested, desktop().softKeyboardRequested)
            assertTrue(key(down, k, ctrl, repeat = 1))
            assertTrue(key(android.view.KeyEvent.ACTION_UP, k, ctrl))
            assertEquals(!requested, desktop().softKeyboardRequested)
            key(down, k, 0)
            key(down, android.view.KeyEvent.KEYCODE_J, ctrl)
            assertTrue(
                "Back's press reaches the activity",
                key(down, android.view.KeyEvent.KEYCODE_BACK, 0),
            )
            assertEquals(!requested, desktop().softKeyboardRequested)
            desktop().shown = false
            assertFalse(desktop().shortcut(android.view.KeyEvent(0, 0, down, k, 0, ctrl)))
            desktop().shown = true
            assertTrue(desktop().shortcut(android.view.KeyEvent(0, 0, down, k, 0, ctrl)))
            assertEquals(requested, desktop().softKeyboardRequested)
        } finally {
            activity.pause().stop().destroy()
            services.collection.exit()
            awaitCollection { !services.collection.state.value.exiting }
        }
    }

    @Test
    fun theDesktopsDrawerReachesTheRoutesWhichSurviveTheActivitysRecreation() {
        // The drawer's Add tile and Connections' Choose session ask the Compose routes for the Add
        // tile picker and the
        // tile's sessions; the desktop hides under them. Recreated, the routes keep their place
        // (its saved state, apart
        // from the desktop's popups').
        val app = RuntimeEnvironment.getApplication()
        val services = seededCollectionServices()
        testApp.use(services)
        var activity =
            Robolectric.buildActivity(
                    MainActivity::class.java,
                    Intent(app, MainActivity::class.java),
                )
                .setup()
        fun desktop() =
            (activity.get().findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
                    as android.view.ViewGroup)
                .getChildAt(0) as com.tntmux.feature.desktop.DesktopView
        fun shown(expected: Boolean) =
            awaitCollection(advanceFrames = true) { desktop().shown == expected }
        try {
            awaitCollection { services.collection.state.value.saved != null }
            shown(true)
            // Compose keeps each view's state under its id: the routes' and the popups' differ, so
            // neither's is lost.
            fun composeViews(view: android.view.View): List<android.view.View> =
                listOfNotNull(view.takeIf { it is androidx.compose.ui.platform.ComposeView }) +
                    ((view as? android.view.ViewGroup)
                        ?.let { g ->
                            (0 until g.childCount).flatMap { composeViews(g.getChildAt(it)) }
                        }
                        .orEmpty())
            val ids = composeViews(activity.get().findViewById(android.R.id.content)).map { it.id }
            assertEquals(2, ids.size)
            assertEquals(ids.toSet().size, 2)
            assertFalse(android.view.View.NO_ID in ids)
            assertNull(activity.get().findViewById<android.view.View>(R.id.crash_prompt))
            desktop().routes!!.connections()
            shown(false)
            val saved = android.os.Bundle().also { activity.saveInstanceState(it) }
            activity.pause().stop().destroy()
            activity =
                Robolectric.buildActivity(
                        MainActivity::class.java,
                        Intent(app, MainActivity::class.java),
                    )
                    .setup(saved)
            // Composed and settled: a back stack that wasn't kept would show the desktop by now.
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
            awaitCollection { services.collection.state.value.saved != null }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
            assertFalse("still under the picker", desktop().shown)
            activity.get().onBackPressedDispatcher.onBackPressed()
            shown(true)
            desktop().routes!!.chooseSession(services.collection.state.value.saved!!.tiles.single())
            shown(false)
            // The reconnect sheet's Another host… leaves for the hosts.
            activity.get().onBackPressedDispatcher.onBackPressed()
            shown(true)
            desktop().routes!!.chooseHost(services.collection.state.value.saved!!.tiles.single())
            shown(false)
            // A tile's host key page asks for its host's key settings.
            activity.get().onBackPressedDispatcher.onBackPressed()
            shown(true)
            desktop().routes!!.hostSettings(host().id)
            shown(false)
            // Its pins load on the terminal service's own thread; Back waits for them, as a person
            // would see them.
            awaitCollection(advanceFrames = true) { hostPinsLoaded(activity.get()) }
            // Drawer Settings opens the Settings route.
            activity.get().onBackPressedDispatcher.onBackPressed()
            shown(true)
            desktop().routes!!.settings()
            shown(false)
            // Notification Open returns from a child route through navigation's launched effect,
            // while retaining the same background connection owner.
            val owned = requireNotNull(services.collection.controller("saved"))
            activity.newIntent(
                Intent(app, MainActivity::class.java).setAction(WorkspaceService.ACTION_OPEN),
            )
            shown(true)
            assertSame(owned, services.collection.controller("saved"))
            assertFalse(activity.get().isFinishing)
        } finally {
            activity.pause().stop().destroy()
            services.collection.exit()
            awaitCollection { !services.collection.state.value.exiting }
        }
    }

    @Test
    fun completedExitClosesTheActivityAndTheNextDeliberateEntryReconnects() {
        val app = RuntimeEnvironment.getApplication()
        val services = seededCollectionServices()
        testApp.use(services)
        fun intent(action: String) = Intent(app, MainActivity::class.java).setAction(action)
        fun launch(intent: Intent, state: android.os.Bundle? = null) =
            Robolectric.buildActivity(MainActivity::class.java, intent).let {
                if (state == null) it.setup() else it.setup(state)
            }
        fun state(seen: Long, process: Int) =
            android.os.Bundle().apply {
                putLong(EXITS_SEEN, seen)
                putInt(EXITS_PROCESS, process)
            }
        fun connected() = services.workspace.state.value.sessions.size == 1
        fun exited() =
            services.workspace.state.value.sessions.isEmpty() &&
                !services.collection.state.value.saved!!.autoResume
        val activities = mutableListOf(launch(intent(Intent.ACTION_MAIN)))
        try {
            awaitCollection(condition = ::connected)
            services.collection.exit()
            // An Exit completing around a recreation still closes the app, never reconnects it.
            activities[0].recreate()
            awaitCollection { !services.collection.state.value.exiting }
            awaitCollection(advanceFrames = true) {
                activities[0].get().isFinishing && !services.collection.state.value.exiting
            }
            assertTrue(exited())
            // A recreated instance whose close was lost closes on resume instead of reconnecting.
            activities += launch(intent(Intent.ACTION_MAIN), state(0, android.os.Process.myPid()))
            assertTrue(activities.last().get().isFinishing)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(exited())
            // Reopening reconnects, including Recents relaunching a task the notification started.
            activities +=
                launch(
                    intent(WorkspaceService.ACTION_OPEN)
                        .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY),
                )
            awaitCollection(condition = ::connected)
            assertTrue(services.collection.state.value.saved!!.autoResume)
            assertFalse(activities.last().get().isFinishing)
            services.collection.exit()
            awaitCollection { !services.collection.state.value.exiting }
            awaitCollection(advanceFrames = true) {
                activities.last().get().isFinishing && !services.collection.state.value.exiting
            }
            // The notification's own Open stays navigation only.
            activities += launch(intent(WorkspaceService.ACTION_OPEN))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(exited())
            assertFalse(activities.last().get().isFinishing)
            // An Activity restored after process death starts from this process's count.
            activities += launch(intent(Intent.ACTION_MAIN), state(0, -1))
            awaitCollection(condition = ::connected)
            assertFalse(activities.last().get().isFinishing)
        } finally {
            activities.forEach { runCatching { it.pause().stop().destroy() } }
            services.collection.exit()
            awaitCollection { !services.collection.state.value.exiting }
        }
    }

    @Test
    fun freshOwnerNeverUsesOldMainIntentBeforeQueuedNotificationOpen() {
        val app = RuntimeEnvironment.getApplication()
        val services = seededCollectionServices()
        // A restored task may carry an old MAIN intent before a queued OPEN.
        // Preload without authorizing admission to make callback ordering deterministic.
        services.collection.foregroundEntry(deliberate = false)
        awaitCollection { services.collection.state.value.saved != null }
        services.collection.backgrounded()
        testApp.use(services)
        val activity =
            Robolectric.buildActivity(
                    MainActivity::class.java,
                    Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN),
                )
                .create()
                .start()
        try {
            awaitCollection { !services.collection.state.value.loading }
            activity
                .stop()
                .restart()
                .start()
                .newIntent(
                    Intent(app, MainActivity::class.java).setAction(WorkspaceService.ACTION_OPEN),
                )
                .resume()
            awaitCollection { !services.collection.state.value.loading }
            assertTrue(
                "queued notification must not authorize saved targets",
                services.workspace.state.value.sessions.isEmpty(),
            )
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            activity.pause().stop().destroy()
            services.collection.exit()
            awaitCollection { !services.collection.state.value.exiting }
        }
    }

    private fun seededCollectionServices(
        fullscreen: String? = null,
        keyBindings: List<SavedKeyBinding> = emptyList(),
    ): com.tntmux.AppGraph {
        val app = RuntimeEnvironment.getApplication()
        val services =
            com.tntmux.AppGraph(app, graphs) {
                object : com.tntmux.ffi.TntmuxCore(com.tntmux.ffi.NoHandle) {
                    override fun suspend() = Unit

                    override fun setSignInListener(listener: com.tntmux.ffi.SignInListener) = Unit

                    override fun setCredentialSource(source: com.tntmux.ffi.CredentialSource) = Unit
                }
            }
        kotlinx.coroutines.runBlocking { services.hostRepository.upsert(host()) }
        app.filesDir.resolve("datastore/collection.json").apply {
            parentFile!!.mkdirs()
            writeBytes(
                CollectionCodec.encode(
                    SavedCollection(
                        tiles =
                            listOf(
                                SavedTile(
                                    "saved",
                                    host().id,
                                    host().connectionFingerprint(),
                                    42u,
                                    com.tntmux.core.model.SessionTargetIdentity(1u, 2u, 3u),
                                    2u,
                                ),
                            ),
                        focusedTileId = "saved",
                        fullscreenTileId = fullscreen,
                    ),
                ),
            )
        }
        app.filesDir
            .resolve("datastore/preferences.json")
            .writeBytes(
                PreferencesCodec.encode(SavedPreferences(keyBindings = keyBindings)),
            )
        return services
    }

    /**
     * The host key settings route shows, its pins loaded or failed: it starts loading, so no
     * indicator means done.
     */
    private fun hostPinsLoaded(activity: android.app.Activity): Boolean {
        fun roots(view: android.view.View): List<androidx.compose.ui.platform.ViewRootForTest> =
            listOfNotNull(view as? androidx.compose.ui.platform.ViewRootForTest) +
                ((view as? android.view.ViewGroup)
                    ?.let { g -> (0 until g.childCount).flatMap { roots(g.getChildAt(it)) } }
                    .orEmpty())
        fun all(
            node: androidx.compose.ui.semantics.SemanticsNode,
        ): List<androidx.compose.ui.semantics.SemanticsNode> =
            listOf(node) + node.children.flatMap(::all)
        val nodes =
            roots(activity.window.decorView).flatMap {
                all(it.semanticsOwner.unmergedRootSemanticsNode)
            }
        val texts = nodes.flatMap {
            it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text).orEmpty()
        }
        val loading = nodes.any {
            it.config
                .getOrNull(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription)
                ?.contains("Loading host pins") == true
        }
        return texts.any { it.text == "Host key settings" } && !loading
    }

    @Test
    fun collectionIoWaitsKeepDeadlinesFrozenWhileRouteWaitsDriveFrames() {
        val handler = android.os.Handler(Looper.getMainLooper())
        var deadlineFired = false
        val deadline = Runnable { deadlineFired = true }
        handler.postDelayed(deadline, 16)
        try {
            var observations = 0
            awaitCollection { ++observations >= 3 }
            assertFalse("an I/O wait must not run a future main-dispatcher timeout", deadlineFired)
        } finally {
            handler.removeCallbacks(deadline)
        }
        var routeReady = false
        val transition = Runnable { routeReady = true }
        handler.postDelayed(transition, 16)
        try {
            awaitCollection(advanceFrames = true) { routeReady }
            assertTrue(routeReady)
        } finally {
            handler.removeCallbacks(transition)
        }
    }

    private fun awaitCollection(advanceFrames: Boolean = false, condition: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(2_000) {
                while (!condition()) {
                    // Only route waits drive frames: I/O waits must leave main-dispatcher deadlines
                    // frozen.
                    if (advanceFrames) main.idleFor(java.time.Duration.ofMillis(16))
                    else main.idle()
                    // The app's stores load and save on `Dispatchers.IO`, in real time that no
                    // test clock drives, so the loop checks its condition every millisecond.
                    // ast-grep-ignore: kotlin-test-delay -- polls `Dispatchers.IO`'s real threads
                    if (!condition()) kotlinx.coroutines.delay(1)
                }
            }
        }
    }

    @Test
    fun networkObserverUsesAvailabilityNotValidationAndReleasesItsCallback() {
        val manager =
            RuntimeEnvironment.getApplication()
                .getSystemService(android.net.ConnectivityManager::class.java)
        val shadow = shadowOf(manager)
        shadow.setActiveNetworkInfo(null)
        val events = mutableListOf<NetworkHint>()
        val subscription = AndroidWorkspaceNetwork(manager).observe(events::add)
        assertEquals(listOf(NetworkHint.OFFLINE), events)
        val callback =
            shadow.networkCallbacks.single { it.javaClass.enclosingMethod?.name == "observe" }
        val network = org.robolectric.shadows.ShadowNetwork.newInstance(123)
        callback.onAvailable(network)
        assertEquals(NetworkHint.AVAILABLE, events.last())
        callback.onLost(network)
        assertEquals(NetworkHint.OFFLINE, events.last())
        shadow.setActiveNetworkInfo(
            org.robolectric.shadows.ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED,
                android.net.ConnectivityManager.TYPE_WIFI,
                0,
                true,
                true,
            ),
        )
        callback.onLost(network) // another default/local network is still available
        assertEquals(NetworkHint.AVAILABLE, events.last())
        subscription.close()
        assertTrue(shadow.networkCallbacks.isEmpty())
    }

    @Test
    fun physicalNetworksReportHandoversWithoutCapabilityCallbacks() {
        val manager =
            RuntimeEnvironment.getApplication()
                .getSystemService(android.net.ConnectivityManager::class.java)
        val shadow = shadowOf(manager)
        shadow.clearAllNetworks()
        fun caps(vararg transports: Int, usable: Boolean = true) =
            org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().also { caps ->
                transports.forEach { shadowOf(caps).addTransportType(it) }
                if (usable)
                    com.tntmux.diagnostics.PHYSICAL_CAPABILITIES.forEach {
                        shadowOf(caps).addCapability(it)
                    }
            }
        val wifi = org.robolectric.shadows.ShadowNetwork.newInstance(7)
        val cell = org.robolectric.shadows.ShadowNetwork.newInstance(8)
        val captive = org.robolectric.shadows.ShadowNetwork.newInstance(12)
        shadow.setNetworkCapabilities(wifi, caps(android.net.NetworkCapabilities.TRANSPORT_WIFI))
        shadow.setNetworkCapabilities(
            cell,
            caps(android.net.NetworkCapabilities.TRANSPORT_CELLULAR),
        )
        shadow.setNetworkCapabilities(
            captive,
            caps(android.net.NetworkCapabilities.TRANSPORT_WIFI, usable = false),
        )
        // Already up when observing begins: seeded, so the replay below is no change.
        for (network in listOf(wifi, captive)) shadow.addNetwork(
            network,
            org.robolectric.shadows.ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED,
                android.net.ConnectivityManager.TYPE_WIFI,
                0,
                true,
                true,
            ),
        )
        manager.activeNetwork?.let {
            shadow.setNetworkCapabilities(
                it,
                caps(
                    android.net.NetworkCapabilities.TRANSPORT_VPN,
                    android.net.NetworkCapabilities.TRANSPORT_WIFI,
                ),
            )
        }
        val active = com.tntmux.diagnostics.transportsOf(manager, manager.activeNetwork)
        val samples = mutableListOf<com.tntmux.diagnostics.NetworkSample>()
        val subscription = AndroidWorkspaceNetwork(manager) { samples += it }.observe {}
        val physical =
            shadow.networkCallbacks.single {
                it.javaClass.enclosingMethod?.name == "registerPhysical"
            }
        // Only up/down: capability, link and blocked-status changes never wake the app for this.
        val overridden = physical.javaClass.declaredMethods.map { it.name }.toSet()
        assertTrue(overridden.containsAll(listOf("onAvailable", "onLost")))
        assertTrue(
            overridden.none {
                it in
                    setOf(
                        "onCapabilitiesChanged",
                        "onLinkPropertiesChanged",
                        "onBlockedStatusChanged",
                        "onLosing",
                        "onUnavailable",
                    )
            },
        )
        physical.onAvailable(wifi)
        physical.onAvailable(cell)
        physical.onLost(wifi)
        physical.onLost(org.robolectric.shadows.ShadowNetwork.newInstance(9))
        val vpn = active.contains("vpn")
        assertEquals(
            listOf(
                com.tntmux.diagnostics.NetworkSample(
                    true,
                    "baseline",
                    "wifi",
                    "wifi:$wifi",
                    vpn,
                    baseline = true,
                ),
                com.tntmux.diagnostics.NetworkSample(true, "wifi", "wifi", "wifi:$wifi", vpn),
                // Cellular beside Wi-Fi is not a new primary.
                com.tntmux.diagnostics.NetworkSample(
                    true,
                    "cellular",
                    "cellular,wifi",
                    "wifi:$wifi",
                    vpn,
                ),
                com.tntmux.diagnostics.NetworkSample(
                    false,
                    "wifi",
                    "cellular",
                    "cellular:$cell",
                    vpn,
                ),
                com.tntmux.diagnostics.NetworkSample(
                    false,
                    "other",
                    "cellular",
                    "cellular:$cell",
                    vpn,
                ),
            ),
            samples,
        )
        assertEquals("", primaryNetwork(emptyMap()))
        assertFalse(com.tntmux.diagnostics.physicalInternet(null))
        assertEquals("bluetooth:$wifi", primaryNetwork(mapOf(wifi to "bluetooth")))
        assertEquals(
            "ethernet:$cell",
            primaryNetwork(mapOf(wifi to "bluetooth", cell to "ethernet")),
        )
        assertEquals("none", com.tntmux.diagnostics.transportsOf(manager, null))
        assertEquals(
            "none",
            com.tntmux.diagnostics.transportsOf(
                manager,
                org.robolectric.shadows.ShadowNetwork.newInstance(10),
            ),
        )
        val bare = org.robolectric.shadows.ShadowNetwork.newInstance(11)
        shadow.setNetworkCapabilities(bare, caps())
        assertEquals("other", com.tntmux.diagnostics.transportsOf(manager, bare))
        shadow.setNetworkCapabilities(
            bare,
            caps(
                android.net.NetworkCapabilities.TRANSPORT_ETHERNET,
                android.net.NetworkCapabilities.TRANSPORT_BLUETOOTH,
            ),
        )
        assertEquals("bluetooth+ethernet", com.tntmux.diagnostics.transportsOf(manager, bare))
        subscription.close()
        assertTrue(shadow.networkCallbacks.isEmpty())
    }

    @Test
    fun aVpnComingUpOrGoingDownRelabelsThePhysicalNetworkWithoutCapabilityCallbacks() {
        val manager =
            RuntimeEnvironment.getApplication()
                .getSystemService(android.net.ConnectivityManager::class.java)
        val shadow = shadowOf(manager)
        shadow.clearAllNetworks()
        fun caps(vararg transports: Int, physical: Boolean) =
            org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().also { caps ->
                transports.forEach { shadowOf(caps).addTransportType(it) }
                if (physical)
                    com.tntmux.diagnostics.PHYSICAL_CAPABILITIES.forEach {
                        shadowOf(caps).addCapability(it)
                    }
            }
        val wifi = org.robolectric.shadows.ShadowNetwork.newInstance(21)
        shadow.setNetworkCapabilities(
            wifi,
            caps(android.net.NetworkCapabilities.TRANSPORT_WIFI, physical = true),
        )
        shadow.addNetwork(
            wifi,
            org.robolectric.shadows.ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED,
                android.net.ConnectivityManager.TYPE_WIFI,
                0,
                true,
                true,
            ),
        )
        // A VPN that does not carry this app's traffic is never counted.
        val other = org.robolectric.shadows.ShadowNetwork.newInstance(23)
        shadow.setNetworkCapabilities(
            other,
            caps(android.net.NetworkCapabilities.TRANSPORT_VPN, physical = false),
        )
        shadow.addNetwork(
            other,
            org.robolectric.shadows.ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED,
                android.net.ConnectivityManager.TYPE_VPN,
                0,
                true,
                true,
            ),
        )
        // The app's own traffic goes through the VPN: the baseline is labelled with it.
        shadow.setActiveNetworkInfo(
            org.robolectric.shadows.ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED,
                android.net.ConnectivityManager.TYPE_VPN,
                0,
                true,
                true,
            ),
        )
        val tunnel = manager.activeNetwork!!
        shadow.setNetworkCapabilities(
            tunnel,
            caps(android.net.NetworkCapabilities.TRANSPORT_VPN, physical = false),
        )
        val samples = mutableListOf<com.tntmux.diagnostics.NetworkSample>()
        val subscription = AndroidWorkspaceNetwork(manager) { samples += it }.observe {}
        val vpn =
            shadow.networkCallbacks.single { it.javaClass.enclosingMethod?.name == "registerVpn" }
        val overridden = vpn.javaClass.declaredMethods.map { it.name }.toSet()
        assertTrue(overridden.containsAll(listOf("onAvailable", "onLost")))
        assertTrue(
            overridden.none {
                it in
                    setOf(
                        "onCapabilitiesChanged",
                        "onLinkPropertiesChanged",
                        "onBlockedStatusChanged",
                        "onLosing",
                        "onUnavailable",
                    )
            },
        )
        vpn.onLost(tunnel)
        vpn.onAvailable(tunnel)
        shadow.networkCallbacks
            .single { it.javaClass.enclosingMethod?.name == "registerPhysical" }
            .onLost(wifi)
        assertEquals(
            listOf(
                com.tntmux.diagnostics.NetworkSample(
                    true,
                    "baseline",
                    "wifi",
                    "wifi:$wifi",
                    true,
                    baseline = true,
                ),
                com.tntmux.diagnostics.NetworkSample(false, "vpn", "wifi", "wifi:$wifi", false),
                com.tntmux.diagnostics.NetworkSample(true, "vpn", "wifi", "wifi:$wifi", true),
                com.tntmux.diagnostics.NetworkSample(false, "wifi", "", "", true),
            ),
            samples,
        )
        subscription.close()
        assertTrue(shadow.networkCallbacks.isEmpty())
    }

    @Config(shadows = [VpnFailingConnectivityShadow::class])
    @Test
    fun aFailedVpnRegistrationKeepsThePhysicalObserver() {
        val manager =
            RuntimeEnvironment.getApplication()
                .getSystemService(android.net.ConnectivityManager::class.java)
        val samples = mutableListOf<com.tntmux.diagnostics.NetworkSample>()
        val subscription = AndroidWorkspaceNetwork(manager) { samples += it }.observe {}
        val callbacks = shadowOf(manager).networkCallbacks
        assertEquals(
            listOf("observe", "registerPhysical"),
            callbacks.mapNotNull { it.javaClass.enclosingMethod?.name }.sorted(),
        )
        assertTrue(samples.single().baseline)
        subscription.close()
        assertTrue(shadowOf(manager).networkCallbacks.isEmpty())
    }

    @Config(shadows = [PhysicalFailingConnectivityShadow::class])
    @Test
    fun physicalNetworkObserverFailureNeverAffectsRecoveryHints() {
        val manager =
            RuntimeEnvironment.getApplication()
                .getSystemService(android.net.ConnectivityManager::class.java)
        val events = mutableListOf<NetworkHint>()
        for (seedFails in listOf(false, true)) {
            PhysicalFailingConnectivityShadow.failSeed = seedFails
            val subscription = AndroidWorkspaceNetwork(manager).observe(events::add)
            assertEquals(1, shadowOf(manager).networkCallbacks.size)
            subscription.close()
            assertTrue(
                "the hint callback is released either way",
                shadowOf(manager).networkCallbacks.isEmpty(),
            )
        }
        PhysicalFailingConnectivityShadow.failSeed = false
        assertEquals(2, events.size)
        assertTrue(events.none { it == NetworkHint.UNKNOWN })
    }

    @Test
    fun serviceRecordsStartCausesRestoresAndServesTheEnergyDump() {
        val tasks = kotlinx.coroutines.test.TestScope()
        val f = CollectionFixture(tasks, twoTileCollection())
        val dir = java.nio.file.Files.createTempDirectory("energy").toFile()
        val platform = FakeEnergyPlatform()
        val recorder =
            com.tntmux.diagnostics.EnergyRecorder(
                com.tntmux.diagnostics.EnergyStore(java.io.File(dir, "energy.json")),
                platform,
                { null },
                { it.run() },
            )
        val controller = restartingService(f, recorder)
        try {
            val service = controller.get()
            fun dump(vararg args: String) =
                service.dumpsys(if (args.isEmpty()) null else arrayOf(*args))
            assertTrue("not promoted yet", dump().contains("service not foreground"))
            service.onStartCommand(null, 0, 1)
            tasks.testScheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            val text = dump()
            assertTrue(text.contains("start ") && text.contains("sticky-restart"))
            assertTrue(text.contains("app background, service foreground"))
            assertTrue("a restore opens a background period", text.contains("open  restored"))
            service.onStartCommand(Intent("unrelated"), 0, 2)
            val json = dump("--json")
            assertTrue(json.contains("\"cause\":\"other\""))
            assertTrue(json.contains("\"backgroundOnlyStart\":true"))
            // A command that neither the tile switch nor the benchmark suite takes goes to the
            // energy readout, which
            // ignores it.
            assertTrue(dump("--tile-layers", "on").contains("app background, service foreground"))
            // The benchmark suite's commands share the entry point too: queries reply at once,
            // while actions queue in order and report through status.
            assertTrue(
                dump("--bench", "bogus").startsWith("bench: Unknown bench command\nbench: tiles"),
            )
            // Status also says whether whole-pixel rows are on, so the runner knows this build has
            // them.
            assertEquals("none\nfailures 0\nwholePixelRows off\n", dump("--bench", "status"))
            assertTrue(dump("--bench", "tiles").startsWith("a window=2 state="))
            assertEquals("queued 1\n", dump("--bench", "focus", "none"))
            assertEquals("queued 2\n", dump("--bench", "focus", "missing"))
            assertEquals("queued 3\n", dump("--bench", "focus", "b"))
            assertEquals("running 3\nfailures 0\nwholePixelRows off\n", dump("--bench", "status"))
            repeat(3) {
                shadowOf(Looper.getMainLooper()).idle()
                tasks.testScheduler.runCurrent()
            }
            assertEquals(
                "a refusal counts though a later action succeeds",
                "ok 3\nfailures 1\nwholePixelRows off\n",
                dump("--bench", "status"),
            )
            assertEquals("b", f.owner.state.value.saved!!.focusedTileId)
            // A refused action reports why: missing is not a tile on the desktop.
            assertEquals("queued 4\n", dump("--bench", "focus", "missing"))
            repeat(3) {
                shadowOf(Looper.getMainLooper()).idle()
                tasks.testScheduler.runCurrent()
            }
            assertEquals(
                "failed 4: Unknown tile\nfailures 2\nwholePixelRows off\n",
                dump("--bench", "status"),
            )
        } finally {
            controller.destroy()
            tasks.testScheduler.runCurrent()
            tasks.backgroundScope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun dumpCommandSwitchesTheDesktopsOutputRate() {
        val tasks = kotlinx.coroutines.test.TestScope()
        val saved = twoTileCollection()
        val f =
            CollectionFixture(
                tasks,
                saved.copy(
                    focusedTileId = "a",
                    viewport = DesktopViewport(100f, 0f, 1f),
                    tiles =
                        listOf(
                            saved.tiles[0].copy(bounds = TileRect(300f, 0f, 220f, 120f)),
                            saved.tiles[1].copy(bounds = TileRect(0f, 180f, 240f, 120f)),
                        ),
                ),
            )
        // The service's dump and the desktop share the graph's switch.
        val tileRates = TileRates()
        val controller = restartingService(f, tileRates = tileRates)
        val service = controller.get()
        fun dump(switch: String) = service.dumpsys(arrayOf("--tile-rates", switch))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.get().setTheme(com.tntmux.core.ui.R.style.Theme_Tntmux)
        activity.setup()
        val targets = PickerTargets()
        val desktop =
            DesktopView(
                activity.get(),
                f.owner,
                TilePicker(activity.get().resources, f.owner, targets, tasks.backgroundScope),
                TileReconnector(
                    f.owner,
                    SessionService { emptyList() },
                    targets,
                    tasks.backgroundScope,
                ),
                appDesktopPanels,
                NoWorkspaceEnergy,
                tileRates,
            )
        fun awaitRate(fps: Int?) =
            awaitCollection(advanceFrames = true) {
                tasks.testScheduler.runCurrent()
                val tile = f.owner.controller("b")
                tile?.state?.value is TerminalUiState.Live && tile.outputRate.value == fps
            }
        fun panTo(x: Float) {
            val move = f.owner.setViewport(DesktopViewport(x, 0f, 1f))
            awaitCollection(advanceFrames = true) {
                tasks.testScheduler.runCurrent()
                move.isCompleted
            }
            assertTrue(kotlinx.coroutines.runBlocking { move.await() })
        }

        try {
            service.onStartCommand(null, 0, 1)
            tasks.testScheduler.runCurrent()
            f.owner.foregroundEntry(deliberate = false)
            tasks.testScheduler.runCurrent()
            activity.get().setContentView(desktop)
            desktop.shown = true
            val expected = "tile rates on: left edge 3 columns, 20% shown, 10 fps\n"
            assertEquals(expected, dump("on"))
            awaitRate(10)

            assertEquals("tile rates off\n", dump("off"))
            // The next desktop layout applies the switch. Keep the same tile clipped by the camera.
            panTo(110f)
            awaitRate(null)
            assertEquals(expected, dump("on"))
            panTo(120f)
            awaitRate(10)
        } finally {
            desktop.release()
            activity.pause().stop().destroy()
            controller.destroy()
            tasks.testScheduler.runCurrent()
            tasks.backgroundScope.cancel()
        }
    }

    @Config(shadows = [FailingConnectivityShadow::class])
    @Test
    fun unavailableNetworkObserverFallsBackToUnknownRatherThanDisablingRecovery() {
        val manager =
            RuntimeEnvironment.getApplication()
                .getSystemService(android.net.ConnectivityManager::class.java)
        val events = mutableListOf<NetworkHint>()
        AndroidWorkspaceNetwork(manager).observe(events::add).close()
        assertEquals(listOf(NetworkHint.UNKNOWN), events)
    }

    @Test
    fun permissionResultAndResumeRefreshObservableStateWithoutAnOpenIntentOrWorkspaceChange() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.getSharedPreferences("workspace_notifications", android.content.Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val services =
            com.tntmux.AppGraph(app, graphs) {
                object : com.tntmux.ffi.TntmuxCore(com.tntmux.ffi.NoHandle) {
                    override fun suspend() = Unit

                    override fun setSignInListener(listener: com.tntmux.ffi.SignInListener) = Unit

                    override fun setCredentialSource(source: com.tntmux.ffi.CredentialSource) = Unit
                }
            }
        testApp.use(services)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val sdk = android.os.Build.VERSION.SDK_INT
        try {
            val activity = controller.get()
            assertFalse(activity.notificationsGranted.value)
            val originalState = services.workspace.state.value
            fun request() =
                org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                    activity,
                    "requestNotificationsOnce",
                )
            request()
            val requested = checkNotNull(shadowOf(activity).lastRequestedPermission)
            assertArrayEquals(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                requested.requestedPermissions,
            )
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            activity.onRequestPermissionsResult(
                requested.requestCode,
                requested.requestedPermissions,
                intArrayOf(PackageManager.PERMISSION_GRANTED),
            )
            assertTrue(
                "permission callback must invalidate UI without any other state change",
                activity.notificationsGranted.value,
            )
            assertTrue(
                "the workspace hears the grant (its service posts again)",
                services.workspace.notificationsAllowed.value,
            )
            assertEquals(originalState, services.workspace.state.value)
            request()
            assertSame(requested, shadowOf(activity).lastRequestedPermission)
            controller.pause()
            shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            controller.resume()
            assertFalse(
                "Settings revocation must be reflected on resume",
                activity.notificationsGranted.value,
            )
            assertFalse(services.workspace.notificationsAllowed.value)
            request()
            assertSame(
                "denial must not repeatedly prompt",
                requested,
                shadowOf(activity).lastRequestedPermission,
            )
            controller.pause()
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            controller.resume()
            assertTrue(activity.notificationsGranted.value)
            assertTrue(services.workspace.notificationsAllowed.value)
            org.robolectric.util.ReflectionHelpers.setStaticField(
                android.os.Build.VERSION::class.java,
                "SDK_INT",
                32,
            )
            controller.pause().resume()
            assertTrue(activity.notificationsGranted.value)
            request()
            assertSame(requested, shadowOf(activity).lastRequestedPermission)
            // Before Android 13 the app's own switch decides alone (as a review found).
            shadowOf(app.getSystemService(NotificationManager::class.java))
                .setNotificationsEnabled(false)
            controller.pause().resume()
            assertFalse(activity.notificationsGranted.value)
            assertFalse(services.workspace.notificationsAllowed.value)
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(
                android.os.Build.VERSION::class.java,
                "SDK_INT",
                sdk,
            )
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun disposingRoutesDuringTeardownKeepsTheOldDesktopLayerVisible() {
        val app = RuntimeEnvironment.getApplication()
        testApp.use(
            com.tntmux.AppGraph(app, graphs) {
                object : com.tntmux.ffi.TntmuxCore(com.tntmux.ffi.NoHandle) {
                    override fun suspend() = Unit

                    override fun setSignInListener(listener: com.tntmux.ffi.SignInListener) = Unit

                    override fun setCredentialSource(source: com.tntmux.ffi.CredentialSource) = Unit
                }
            },
        )
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        fun show(value: Boolean) =
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                activity,
                "desktopShown",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    Boolean::class.javaPrimitiveType,
                    value,
                ),
            )
        val desktop =
            org.robolectric.util.ReflectionHelpers.getField<com.tntmux.feature.desktop.DesktopView>(
                activity,
                "desktopView",
            )
        org.robolectric.util.ReflectionHelpers.setField(activity, "desktopRoutes", 0)
        try {
            show(true)
            show(false)
            assertEquals(
                android.view.View.GONE,
                desktop.visibility,
            ) // Live navigation still clears.
            show(true)
            org.robolectric.util.ReflectionHelpers.setField(
                activity,
                "mChangingConfigurations",
                true,
            )
            show(false)
            assertEquals(android.view.View.VISIBLE, desktop.visibility)
            org.robolectric.util.ReflectionHelpers.setField(
                activity,
                "mChangingConfigurations",
                false,
            )
            show(true)
            org.robolectric.util.ReflectionHelpers.setField(activity, "destroying", true)
            show(false)
            assertEquals(android.view.View.VISIBLE, desktop.visibility)
            org.robolectric.util.ReflectionHelpers.setField(activity, "destroying", false)
            show(true)
            activity.finish()
            show(false)
            assertEquals(android.view.View.VISIBLE, desktop.visibility)
            assertTrue(desktop.shown)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun activityEntryAndStaleNotificationOpenNeverCreateAConnection() {
        val app = RuntimeEnvironment.getApplication()
        var boundaries = 0
        val called = kotlinx.coroutines.CompletableDeferred<Unit>()
        val services =
            com.tntmux.AppGraph(app, graphs) {
                object : com.tntmux.ffi.TntmuxCore(com.tntmux.ffi.NoHandle) {
                    override fun suspend() {
                        boundaries++
                        called.complete(Unit)
                    }

                    override fun setSignInListener(listener: com.tntmux.ffi.SignInListener) = Unit

                    override fun setCredentialSource(source: com.tntmux.ffi.CredentialSource) = Unit
                }
            }
        testApp.use(services)
        val activity =
            Robolectric.buildActivity(
                    MainActivity::class.java,
                    Intent(app, MainActivity::class.java).setAction(WorkspaceService.ACTION_OPEN),
                )
                .setup()
        try {
            activity.newIntent(Intent("unrelated"))
            activity.newIntent(Intent(WorkspaceService.ACTION_OPEN))
            assertEquals(WorkspacePhase.IDLE, services.workspace.state.value.phase)
            assertTrue(services.workspace.state.value.sessions.isEmpty())
            activity.pause().stop()
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeout(2_000) { called.await() }
            }
            // Observing the native call's entry is not completion of its
            // dispatcher return or the workspace drain it belongs to.
            awaitCollection { services.workspace.state.value.phase == WorkspacePhase.IDLE }
            assertEquals(1, boundaries)
            // Exercise the adapter's immediate-return path as well as the
            // production IO dispatch above. Neither may reopen a connection.
            kotlinx.coroutines.runBlocking {
                FfiTerminalService(services.core, NoSignIns, Dispatchers.Unconfined)
                    .suspendConnections()
            }
            assertEquals(2, boundaries)
            assertEquals(WorkspacePhase.IDLE, services.workspace.state.value.phase)
            assertTrue(services.workspace.state.value.sessions.isEmpty())
        } finally {
            activity.destroy()
        }
    }

    @Test
    fun applicationWiringKeepsOneCoordinatorAndDefersSshUntilForegroundPromotion() {
        val app = RuntimeEnvironment.getApplication()
        var created = 0
        var signInListener: com.tntmux.ffi.SignInListener? = null
        var credentials: com.tntmux.ffi.CredentialSource? = null
        val services =
            com.tntmux.AppGraph(app, graphs) { config ->
                created++
                assertTrue(config.hostPinsFile!!.endsWith("host_pins"))
                object : com.tntmux.ffi.TntmuxCore(com.tntmux.ffi.NoHandle) {
                    override fun setSignInListener(listener: com.tntmux.ffi.SignInListener) {
                        signInListener = listener
                    }

                    override fun setCredentialSource(source: com.tntmux.ffi.CredentialSource) {
                        credentials = source
                    }
                }
            }
        assertEquals(0, created)
        val workspace = services.workspace
        assertEquals(1, created)
        // Tailscale sign-in links reach every tile through the one terminal service.
        val link = "https://login.tailscale.com/a/wired"
        checkNotNull(signInListener).onSignInRequired(1u, host().address, 22u, "tim", link)
        assertEquals(listOf(link), workspace.terminalService.signIns.value.values.toList())
        signInListener!!.onSignInFinished(1u)
        assertTrue(workspace.terminalService.signIns.value.isEmpty())
        // The core fetches saved passwords from the app's store, which it never holds itself.
        assertTrue(credentials is com.tntmux.core.tmux.AppCredentials)
        assertSame(workspace, services.workspace)
        assertSame(workspace.terminalService, services.terminalService)
        val pending = workspace.openSession(host(), 42u)
        assertNull(pending.engine.emulator.value)
        // Each tile's panes choose from every registered program plugin.
        assertSame(Programs.all, pending.programs.plugins)
        val request = shadowOf(app).nextStartedService
        assertEquals(WorkspaceService.ACTION_START, request.action)
        assertEquals(
            workspace.state.value.epoch,
            request.getLongExtra(WorkspaceService.EXTRA_EPOCH, -1),
        )
        workspace.serviceStartFailed(workspace.state.value.epoch)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(WorkspacePhase.IDLE, workspace.state.value.phase)
    }

    @Test
    fun actualManifestDeclaresPersistentSpecialUseServiceAndRequiredPermissions() {
        val app = RuntimeEnvironment.getApplication()
        val info =
            app.packageManager.getServiceInfo(
                ComponentName(app, WorkspaceService::class.java),
                PackageManager.GET_META_DATA,
            )
        // The manifest names TntmuxApplication relative to the module namespace (`com.tntmux`),
        // not `app.packageName` (which carries `.dev` in local builds); this class's @Config
        // replaces it at runtime.
        val application =
            javax.xml.parsers.DocumentBuilderFactory.newInstance()
                .apply { isNamespaceAware = true }
                .newDocumentBuilder()
                .parse(java.io.File("src/main/AndroidManifest.xml"))
                .getElementsByTagName("application")
                .item(0) as org.w3c.dom.Element
        val manifestName =
            application.getAttributeNS("http://schemas.android.com/apk/res/android", "name")
        assertEquals(
            TntmuxApplication::class.java.name,
            if (manifestName.startsWith(".")) "com.tntmux$manifestName" else manifestName,
        )
        assertFalse(info.exported)
        assertEquals(0, info.flags and ServiceInfo.FLAG_STOP_WITH_TASK)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, info.foregroundServiceType)
        val permissions =
            checkNotNull(
                    app.packageManager
                        .getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
                        .requestedPermissions,
                )
                .toSet()
        assertTrue(
            permissions.containsAll(
                listOf(
                    Manifest.permission.FOREGROUND_SERVICE,
                    Manifest.permission.FOREGROUND_SERVICE_SPECIAL_USE,
                    Manifest.permission.POST_NOTIFICATIONS,
                ),
            ),
        )
    }

    @Test
    fun notificationsBannerAsksWhileAndroidMayPromptElseOpensTheAppsNotificationSettings() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.getSharedPreferences("workspace_notifications", android.content.Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val services =
            com.tntmux.AppGraph(app, graphs) {
                object : com.tntmux.ffi.TntmuxCore(com.tntmux.ffi.NoHandle) {
                    override fun suspend() = Unit

                    override fun setSignInListener(listener: com.tntmux.ffi.SignInListener) = Unit

                    override fun setCredentialSource(source: com.tntmux.ffi.CredentialSource) = Unit
                }
            }
        testApp.use(services)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val sdk = android.os.Build.VERSION.SDK_INT
        try {
            val activity = controller.get()
            // The desktop's banner taps through the activity (the routes' banner gets the same
            // callback).
            fun tap() = desktopOf(activity).enableNotifications()
            fun settings() =
                shadowOf(activity).nextStartedActivity?.also {
                    assertEquals(
                        android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                        it.action,
                    )
                    assertEquals(
                        app.packageName,
                        it.getStringExtra(android.provider.Settings.EXTRA_APP_PACKAGE),
                    )
                }
            // Never asked (tiles that weren't added here): Android's prompt.
            tap()
            val first = checkNotNull(shadowOf(activity).lastRequestedPermission)
            assertArrayEquals(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                first.requestedPermissions,
            )
            assertNull(settings())
            // Asked and Android won't show it again: the app's notification settings.
            tap()
            assertSame(first, shadowOf(activity).lastRequestedPermission)
            assertNotNull(settings())
            // Denied once, Android shows it once more.
            shadowOf(app.packageManager)
                .setShouldShowRequestPermissionRationale(
                    Manifest.permission.POST_NOTIFICATIONS,
                    true,
                )
            tap()
            assertNotSame(first, shadowOf(activity).lastRequestedPermission)
            assertNull(settings())
            // Before Android 13 there's no prompt.
            org.robolectric.util.ReflectionHelpers.setStaticField(
                android.os.Build.VERSION::class.java,
                "SDK_INT",
                32,
            )
            val last = shadowOf(activity).lastRequestedPermission
            tap()
            assertSame(last, shadowOf(activity).lastRequestedPermission)
            assertNotNull(settings())
            // A Settings app without the notification screen: the app's details instead.
            val details =
                Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.fromParts("package", app.packageName, null),
                )
            shadowOf(app.packageManager)
                .addResolveInfoForIntent(
                    details,
                    android.content.pm.ResolveInfo().apply {
                        activityInfo =
                            android.content.pm.ActivityInfo().apply {
                                packageName = "com.android.settings"
                                name = "AppInfo"
                            }
                    },
                )
            shadowOf(app).checkActivities(true)
            tap()
            val fallback = checkNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(
                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                fallback.action,
            )
            assertEquals(details.data, fallback.data)
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(
                android.os.Build.VERSION::class.java,
                "SDK_INT",
                sdk,
            )
            controller.pause().stop().destroy()
        }
    }

    private fun desktopOf(activity: MainActivity): com.tntmux.feature.desktop.DesktopView =
        org.robolectric.util.ReflectionHelpers.getField(activity, "desktopView")

    @Test
    fun turningNotificationsOnPostsTheWorkspaceNotificationAgain() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifications = shadowOf(app.getSystemService(NotificationManager::class.java))
        val raw = FakeTerminalService()
        val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val workspace =
            testWorkspace(raw, ownerScope, {}) { host, id, target, tileOwner, energy, service, scope
                ->
                TerminalController(
                    host,
                    id,
                    target,
                    tileOwner,
                    energy,
                    service,
                    TerminalEngineFactory { FakeTerminalEngine() },
                    Programs.all,
                    scope,
                    Dispatchers.Main.immediate,
                    detachDispatcher = Dispatchers.Main.immediate,
                )
            }
        testApp.serviceGraph = serviceGraph(workspace)
        // With no workspace open, access posts nothing.
        workspace.notificationAccess(true)
        val controller = Robolectric.buildService(WorkspaceService::class.java).create()
        var destroyed = false
        try {
            val service = controller.get()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(notifications.getNotification(WorkspaceService.NOTIFICATION_ID))
            workspace.notificationAccess(false)
            workspace.openSession(host(), 42u)
            service.onStartCommand(
                Intent(service, WorkspaceService::class.java)
                    .setAction(WorkspaceService.ACTION_START)
                    .putExtra(WorkspaceService.EXTRA_EPOCH, workspace.state.value.epoch),
                0,
                1,
            )
            shadowOf(Looper.getMainLooper()).idle()
            // Android dropped the post made while notifications were off.
            app.getSystemService(NotificationManager::class.java)
                .cancel(WorkspaceService.NOTIFICATION_ID)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(notifications.getNotification(WorkspaceService.NOTIFICATION_ID))
            // The activity's resume or permission result turns them on: posted again, with its
            // Exit.
            workspace.notificationAccess(true)
            shadowOf(Looper.getMainLooper()).idle()
            val posted =
                checkNotNull(notifications.getNotification(WorkspaceService.NOTIFICATION_ID))
            assertEquals(
                WorkspaceService.ACTION_EXIT,
                shadowOf(posted.actions.single().actionIntent).savedIntent.action,
            )
            // Off, then on in Android's settings while the app is in the background: its broadcast
            // says so.
            notifications.setNotificationsEnabled(false)
            app.sendBroadcast(Intent(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(workspace.notificationsAllowed.value)
            app.getSystemService(NotificationManager::class.java)
                .cancel(WorkspaceService.NOTIFICATION_ID)
            notifications.setNotificationsEnabled(true)
            app.sendBroadcast(Intent(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(workspace.notificationsAllowed.value)
            assertNotNull(notifications.getNotification(WorkspaceService.NOTIFICATION_ID))
            // A destroyed service no longer listens.
            controller.destroy()
            destroyed = true
            notifications.setNotificationsEnabled(false)
            app.sendBroadcast(Intent(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(workspace.notificationsAllowed.value)
        } finally {
            if (!destroyed) controller.destroy()
            workspace.disconnectAll()
            shadowOf(Looper.getMainLooper()).idle()
            ownerScope.cancel()
        }
    }

    @Test
    fun foregroundNotificationWorksWithDeniedPermissionAndExitDoesNotDependOnActivity() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val raw = FakeTerminalService()
        val finalBoundary = kotlinx.coroutines.CompletableDeferred<Unit>()
        val boundary =
            object : TerminalService by raw {
                override suspend fun suspendConnections() {
                    raw.suspendConnections()
                    if (raw.suspendCalls == 3) finalBoundary.await()
                }
            }
        val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        // The tile stands shown in the foreground, as the desktop shows it: it attaches only then.
        val presentation = Any()
        val exits = ExitBarrier()
        val workspace =
            testWorkspace(boundary, ownerScope, {}, exitBarrier = exits) {
                host,
                id,
                target,
                tileOwner,
                energy,
                service,
                scope ->
                TerminalController(
                        host,
                        id,
                        target,
                        tileOwner,
                        energy,
                        service,
                        TerminalEngineFactory { FakeTerminalEngine() },
                        Programs.all,
                        scope,
                        Dispatchers.Main.immediate,
                        detachDispatcher = Dispatchers.Main.immediate,
                    )
                    .also { it.showPresentation(presentation) }
            }
        workspace.uiForegrounded()
        // The notification's Exit is the collection's, over this workspace.
        testApp.serviceGraph =
            serviceGraph(
                workspace,
                CollectionCoordinator(
                    CollectionFakeRepository(),
                    FakePreferencesRepository(),
                    object : HostRepository {
                        override val catalog = MutableStateFlow(HostCatalog())

                        override suspend fun snapshot() = catalog.value

                        override suspend fun upsert(host: SavedHost) = Unit

                        override suspend fun delete(id: String) = Unit

                        override suspend fun setFavorite(id: String, favorite: Boolean) = Unit
                    },
                    workspace,
                    ownerScope,
                    exits,
                    clients = TmuxClientService { _, _ -> emptyList() },
                    sessions = SessionService { emptyList() },
                ),
            )
        workspace.openSession(host(), 42u)
        val controller = Robolectric.buildService(WorkspaceService::class.java).create()
        try {
            val service = controller.get()
            val start =
                Intent(service, WorkspaceService::class.java)
                    .setAction(WorkspaceService.ACTION_START)
                    .putExtra(WorkspaceService.EXTRA_EPOCH, workspace.state.value.epoch)
            val stale =
                Intent(start)
                    .putExtra(WorkspaceService.EXTRA_EPOCH, workspace.state.value.epoch + 1)
            assertEquals(Service.START_STICKY, service.onStartCommand(stale, 0, 10))
            assertEquals(WorkspacePhase.STARTING, workspace.state.value.phase)
            assertEquals(
                "stale epoch cannot start SSH before its matching command",
                0,
                raw.openCalls,
            )
            assertEquals(Service.START_STICKY, service.onStartCommand(start, 0, 1))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, raw.openCalls)
            val notification =
                shadowOf(app.getSystemService(NotificationManager::class.java))
                    .getNotification(WorkspaceService.NOTIFICATION_ID)
            assertNotNull(notification)
            val open = shadowOf(notification.contentIntent).savedIntent
            assertEquals(WorkspaceService.ACTION_OPEN, open.action)
            assertEquals(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
                open.flags,
            )
            assertEquals(ComponentName(app, MainActivity::class.java), open.component)
            assertEquals(
                WorkspaceService.ACTION_EXIT,
                shadowOf(notification.actions.single().actionIntent).savedIntent.action,
            )
            assertNull(service.onBind(Intent()))
            service.onStartCommand(start, 0, 2)
            workspace.controller(WorkspaceKey(host().id, 42u))!!.start()
            assertEquals(1, raw.openCalls)
            val exit = shadowOf(notification.actions.single().actionIntent).savedIntent
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            raw.suspendGate = gate
            raw.suspendFailure = IllegalStateException("native cleanup failed")
            service.onStartCommand(exit, 0, 3)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(WorkspacePhase.STOPPING, workspace.state.value.phase)
            service.onStartCommand(start, 0, 30)
            assertEquals("Disconnecting…", foregroundText(service))
            assertEquals("a queued start during Exit must not reconnect", 1, raw.openCalls)
            assertEquals(
                "Disconnecting…",
                shadowOf(app.getSystemService(NotificationManager::class.java))
                    .getNotification(WorkspaceService.NOTIFICATION_ID)
                    .extras
                    .getString(android.app.Notification.EXTRA_TEXT),
            )
            gate.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(WorkspacePhase.FAILED, workspace.state.value.phase)
            service.onStartCommand(start, 0, 31)
            assertEquals("Cleanup failed — retry Exit", foregroundText(service))
            assertEquals("a queued start after failed Exit must not reconnect", 1, raw.openCalls)
            assertEquals(
                "Cleanup failed — retry Exit",
                shadowOf(app.getSystemService(NotificationManager::class.java))
                    .getNotification(WorkspaceService.NOTIFICATION_ID)
                    .extras
                    .getString(android.app.Notification.EXTRA_TEXT),
            )
            raw.suspendFailure = null
            service.onStartCommand(exit, 0, 4)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                "Exit must retain the service until its final native boundary returns",
                WorkspacePhase.STOPPING,
                workspace.state.value.phase,
            )
            assertEquals(3, raw.suspendCalls)
            assertEquals(
                "Disconnecting…",
                shadowOf(app.getSystemService(NotificationManager::class.java))
                    .getNotification(WorkspaceService.NOTIFICATION_ID)
                    .extras
                    .getString(android.app.Notification.EXTRA_TEXT),
            )
            finalBoundary.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(WorkspacePhase.IDLE, workspace.state.value.phase)
            assertEquals(1, raw.connections.single().detaches)
            assertEquals(3, raw.suspendCalls)
            assertNull(
                shadowOf(app.getSystemService(NotificationManager::class.java))
                    .getNotification(WorkspaceService.NOTIFICATION_ID),
            )
            service.onStartCommand(start, 0, 5)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("stale start after Exit must not reconnect", 1, raw.openCalls)
        } finally {
            finalBoundary.complete(Unit)
            controller.destroy()
            ownerScope.cancel()
        }
    }

    @Test
    fun failedPromotionDoesNotOpenSshAndLegacyPromotionAndServiceDestructionCleanUp() {
        val raw = FakeTerminalService()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        // The tile stands shown in the foreground, as the desktop shows it: it attaches only then.
        val presentation = Any()
        val workspace =
            testWorkspace(raw, scope, {}) { host, id, target, tileOwner, energy, service, owner ->
                TerminalController(
                        host,
                        id,
                        target,
                        tileOwner,
                        energy,
                        service,
                        TerminalEngineFactory { FakeTerminalEngine() },
                        Programs.all,
                        owner,
                        Dispatchers.Main.immediate,
                        detachDispatcher = Dispatchers.Main.immediate,
                    )
                    .also { it.showPresentation(presentation) }
            }
        workspace.uiForegrounded()
        testApp.serviceGraph = serviceGraph(workspace)
        workspace.openSession(host(), 42u)
        val controller = Robolectric.buildService(WorkspaceService::class.java).create()
        val sdk = android.os.Build.VERSION.SDK_INT
        try {
            val service = controller.get()
            fun start() =
                Intent(service, WorkspaceService::class.java)
                    .setAction(WorkspaceService.ACTION_START)
                    .putExtra(WorkspaceService.EXTRA_EPOCH, workspace.state.value.epoch)
            shadowOf(service)
                .setThrowInStartForeground(
                    IllegalStateException("foreground permission unavailable"),
                )
            service.onStartCommand(start(), 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(WorkspacePhase.IDLE, workspace.state.value.phase)
            assertEquals(0, raw.openCalls)
            assertNotNull(workspace.state.value.error)
            assertNull(
                "failed promotion must not leave an un-owned notification",
                shadowOf(
                        RuntimeEnvironment.getApplication()
                            .getSystemService(NotificationManager::class.java),
                    )
                    .getNotification(WorkspaceService.NOTIFICATION_ID),
            )
            workspace.openSession(host(), 42u)
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 10))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(WorkspacePhase.IDLE, workspace.state.value.phase)
            assertEquals(0, raw.openCalls)
            workspace.openSession(host(), 42u)
            shadowOf(service).setThrowInStartForeground(null)
            // Branch/wiring proof on the one pinned runtime, not a claim of
            // real API-33 OS parity or a second downloaded Android runtime.
            org.robolectric.util.ReflectionHelpers.setStaticField(
                android.os.Build.VERSION::class.java,
                "SDK_INT",
                33,
            )
            service.onStartCommand(start(), 0, 2)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, raw.openCalls)
            service.onStartCommand(null, 0, 3)
            assertEquals(
                Service.START_NOT_STICKY,
                service.onStartCommand(Intent("unrelated"), 0, 4),
            )
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(WorkspacePhase.IDLE, workspace.state.value.phase)
            assertEquals(1, raw.connections.single().detaches)
            assertNull(
                "destroying the owning service must clear its notification",
                shadowOf(
                        RuntimeEnvironment.getApplication()
                            .getSystemService(NotificationManager::class.java),
                    )
                    .getNotification(WorkspaceService.NOTIFICATION_ID),
            )
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(
                android.os.Build.VERSION::class.java,
                "SDK_INT",
                sdk,
            )
            workspace.disconnectAll()
            shadowOf(Looper.getMainLooper()).idle()
            scope.cancel()
        }
    }

    @Test
    fun destroyingLiveServiceDuringDrainClearsNotificationAndStaleServiceSparesReplacement() {
        val app = RuntimeEnvironment.getApplication()
        val notifications = shadowOf(app.getSystemService(NotificationManager::class.java))
        val raw = FakeTerminalService()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val workspace =
            testWorkspace(raw, scope, {}) { host, id, target, tileOwner, energy, service, owner ->
                TerminalController(
                    host,
                    id,
                    target,
                    tileOwner,
                    energy,
                    service,
                    TerminalEngineFactory { FakeTerminalEngine() },
                    Programs.all,
                    owner,
                    Dispatchers.Main.immediate,
                    detachDispatcher = Dispatchers.Main.immediate,
                )
            }
        workspace.uiForegrounded()
        testApp.serviceGraph = serviceGraph(workspace)
        workspace.openSession(host(), 42u)
        val activeControllers =
            mutableListOf<org.robolectric.android.controller.ServiceController<WorkspaceService>>()
        fun createService() =
            Robolectric.buildService(WorkspaceService::class.java)
                .create()
                .also(activeControllers::add)
        fun destroyService(
            controller: org.robolectric.android.controller.ServiceController<WorkspaceService>,
        ) {
            if (activeControllers.remove(controller)) controller.destroy()
        }
        try {
            fun start(service: WorkspaceService) =
                Intent(service, WorkspaceService::class.java)
                    .setAction(WorkspaceService.ACTION_START)
                    .putExtra(WorkspaceService.EXTRA_EPOCH, workspace.state.value.epoch)

            val first = createService()
            // Unpromoted service ignores state updates and notification-access flips.
            workspace.notificationAccess(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(notifications.getNotification(WorkspaceService.NOTIFICATION_ID))

            // Promote first service, then destroy while drain suspends in STOPPING: notification
            // must be cleared rather than re-posted with a disconnecting message.
            first.get().onStartCommand(start(first.get()), 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(notifications.getNotification(WorkspaceService.NOTIFICATION_ID))
            val drainGate = kotlinx.coroutines.CompletableDeferred<Unit>()
            raw.suspendGate = drainGate
            destroyService(first)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(WorkspacePhase.STOPPING, workspace.state.value.phase)
            assertNull(
                "destroying the foreground owner during STOPPING must not re-post notification",
                notifications.getNotification(WorkspaceService.NOTIFICATION_ID),
            )
            drainGate.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(WorkspacePhase.IDLE, workspace.state.value.phase)

            // Superseded service never posts on non-IDLE state or notification-access updates,
            // and its destruction spares a promoted replacement's notification.
            workspace.openSession(host(), 42u)
            val stale = createService()
            stale.get().onStartCommand(start(stale.get()), 0, 2)
            shadowOf(Looper.getMainLooper()).idle()
            val second = createService()
            second.get().onStartCommand(start(second.get()), 0, 3)
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(notifications.getNotification(WorkspaceService.NOTIFICATION_ID))

            // Destroy second while drain is held in STOPPING; stale is still alive (superseded)
            // and must not re-post on either the STOPPING emission or notificationAccess flip.
            val staleDrainGate = kotlinx.coroutines.CompletableDeferred<Unit>()
            raw.suspendGate = staleDrainGate
            destroyService(second)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(WorkspacePhase.STOPPING, workspace.state.value.phase)
            assertNull(notifications.getNotification(WorkspaceService.NOTIFICATION_ID))
            workspace.notificationAccess(false)
            workspace.notificationAccess(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(notifications.getNotification(WorkspaceService.NOTIFICATION_ID))
            staleDrainGate.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(WorkspacePhase.IDLE, workspace.state.value.phase)
            destroyService(stale)
            shadowOf(Looper.getMainLooper()).idle()

            // A superseded service entering stopIdle() or onDestroy() while a replacement owns the
            // foreground must detach without cancelling the replacement's notification.
            val tasks = kotlinx.coroutines.test.TestScope()
            val f = CollectionFixture(tasks, twoTileCollection())
            f.repo.loadGate = kotlinx.coroutines.CompletableDeferred()
            testApp.serviceGraph = serviceGraph(f.workspace, f.owner)
            val superseded = createService()
            superseded.get().onStartCommand(null, 0, 1)
            val replacement = createService()
            replacement.get().onStartCommand(null, 0, 2)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(f.workspace.hasForegroundOwner)
            assertNotNull(notifications.getNotification(WorkspaceService.NOTIFICATION_ID))
            // Deliver ACTION_START to superseded while IDLE: enters stopIdle() with replacement
            // owning the foreground, so it must detach rather than cancel NOTIFICATION_ID.
            superseded
                .get()
                .onStartCommand(
                    Intent(superseded.get(), WorkspaceService::class.java)
                        .setAction(WorkspaceService.ACTION_START),
                    0,
                    3,
                )
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(
                "superseded stopIdle() must spare the replacement's notification",
                notifications.getNotification(WorkspaceService.NOTIFICATION_ID),
            )
            destroyService(superseded)
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(
                "superseded onDestroy() must spare the replacement's notification",
                notifications.getNotification(WorkspaceService.NOTIFICATION_ID),
            )
            destroyService(replacement)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(notifications.getNotification(WorkspaceService.NOTIFICATION_ID))
            f.repo.loadGate!!.complete(Unit)
            tasks.testScheduler.runCurrent()
            tasks.backgroundScope.cancel()
        } finally {
            activeControllers.toList().forEach(::destroyService)
            workspace.disconnectAll()
            shadowOf(Looper.getMainLooper()).idle()
            scope.cancel()
        }
    }

    private fun verifyRecreationAfterNotificationOpenPreservesRoute(coldOpen: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        val services = seededCollectionServices()
        testApp.use(services)
        val launchIntent =
            Intent(app, MainActivity::class.java).apply {
                if (coldOpen) setAction(WorkspaceService.ACTION_OPEN)
            }
        var activity = Robolectric.buildActivity(MainActivity::class.java, launchIntent).setup()
        fun desktop(): DesktopView =
            (activity.get().findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
                    as ViewGroup)
                .getChildAt(0) as DesktopView
        fun shown(expected: Boolean) =
            awaitCollection(advanceFrames = true) { desktop().shown == expected }
        try {
            awaitCollection { services.collection.state.value.saved != null }
            shown(true)
            if (!coldOpen) {
                activity.newIntent(
                    Intent(app, MainActivity::class.java).setAction(WorkspaceService.ACTION_OPEN),
                )
            }
            // Let Compose settle the initial ACTION_OPEN effect and start collecting route
            // requests before navigating to Settings.
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
            assertEquals(WorkspaceService.ACTION_OPEN, activity.get().intent.action)

            // Navigate to Settings, then recreate carrying the Activity's current ACTION_OPEN
            // intent (simulating rotation). Settings must stay open instead of returning to
            // desktop, while preserving intent.action for deliberateEntry().
            desktop().routes!!.settings()
            shown(false)

            val currentIntent = Intent(activity.get().intent)
            val saved = android.os.Bundle().also { activity.saveInstanceState(it) }
            activity.pause().stop().destroy()
            activity =
                Robolectric.buildActivity(MainActivity::class.java, currentIntent).setup(saved)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
            awaitCollection { services.collection.state.value.saved != null }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
            assertEquals(WorkspaceService.ACTION_OPEN, activity.get().intent.action)
            assertFalse(deliberateEntry(activity.get().intent))
            assertFalse("recreation must preserve the active route", desktop().shown)

            // A fresh notification tap after recreation still returns to the desktop.
            activity.newIntent(
                Intent(app, MainActivity::class.java).setAction(WorkspaceService.ACTION_OPEN),
            )
            shown(true)
        } finally {
            activity.pause().stop().destroy()
            services.collection.exit()
            awaitCollection { !services.collection.state.value.exiting }
        }
    }

    @Test
    fun activityRecreationAfterColdNotificationOpenPreservesRouteBackStack() {
        verifyRecreationAfterNotificationOpenPreservesRoute(coldOpen = true)
    }

    @Test
    fun activityRecreationAfterWarmNotificationOpenPreservesRouteBackStack() {
        verifyRecreationAfterNotificationOpenPreservesRoute(coldOpen = false)
    }

    @Test
    fun theAppsSshKeysLiveInTheirOwnFile() {
        val app = RuntimeEnvironment.getApplication()
        val stored =
            com.tntmux.core.keyvault.StoredSshKey(
                "ssh-ed25519 AAAAheld tntmux-android",
                "SHA256:held",
                com.tntmux.core.keyvault.KeyStorage.KEYSTORE,
            )
        app.filesDir.resolve("datastore/ssh_keys.json").apply {
            parentFile!!.mkdirs()
            writeBytes(
                com.tntmux.core.keyvault.SshKeysCodec.encode(
                    com.tntmux.core.keyvault.SshKeys(
                        keys = mapOf(com.tntmux.core.keyvault.DEVICE_KEY_ID to stored),
                    ),
                ),
            )
        }
        val services =
            com.tntmux.AppGraph(app, graphs) {
                object : com.tntmux.ffi.TntmuxCore(com.tntmux.ffi.NoHandle) {
                    override fun setSignInListener(listener: com.tntmux.ffi.SignInListener) = Unit

                    override fun setCredentialSource(source: com.tntmux.ffi.CredentialSource) = Unit
                }
            }
        assertEquals(
            stored,
            kotlinx.coroutines.runBlocking { services.sshKeys.existingDeviceKey() },
        )
    }

    @Test
    fun mainActivityShowsCrashPromptForUnacknowledgedCrashAndHidesAfterAcknowledge() {
        val app = RuntimeEnvironment.getApplication()
        val crashDir = java.io.File(app.noBackupFilesDir, "crashes-activity-test")
        crashDir.deleteRecursively()
        try {
            val store = com.tntmux.diagnostics.CrashStore(crashDir, clock = { 1_700_000_000_000L })
            val crashId =
                store.recordJvmCrash(
                    threadName = "main",
                    throwable = IllegalStateException("launch prompt test"),
                    versionName = "0.0.1",
                    versionCode = 1L,
                    sdkInt = 37,
                    abis = listOf("arm64-v8a"),
                    breadcrumbs = com.tntmux.diagnostics.BreadcrumbSnapshot(emptyList(), 0L),
                    pid = 7001,
                )!!
            val services =
                com.tntmux.AppGraph(app, graphs, crashStore = store) {
                    object : com.tntmux.ffi.TntmuxCore(com.tntmux.ffi.NoHandle) {
                        override fun suspend() = Unit

                        override fun setSignInListener(
                            listener: com.tntmux.ffi.SignInListener,
                        ) = Unit

                        override fun setCredentialSource(
                            source: com.tntmux.ffi.CredentialSource,
                        ) = Unit
                    }
                }
            testApp.use(services)
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            try {
                // Wait for the background startup scan on tntmux-energy to populate the flow.
                awaitCollection { services.crashes.unacknowledgedCrash.value != null }
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(crashId, services.crashes.unacknowledgedCrash.value?.id)
                assertNotNull(controller.get().findViewById<android.view.View>(R.id.crash_prompt))

                // Clicking "View & share" acknowledges the crash and navigates to the crash report.
                val promptView =
                    controller
                        .get()
                        .findViewById<androidx.compose.ui.platform.ComposeView>(
                            R.id.crash_prompt,
                        )
                assertNotNull(promptView)
                services.crashes.acknowledge(crashId)
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(controller.get().findViewById<android.view.View>(R.id.crash_prompt))
            } finally {
                controller.pause().stop().destroy()
            }
        } finally {
            crashDir.deleteRecursively()
        }
    }

    @Test
    fun pauseAndWindowFocusLossWithoutStopKeepWorkspaceForegroundAndOutputActive() {
        val app = RuntimeEnvironment.getApplication()
        val services = seededCollectionServices()
        testApp.use(services)
        val activity =
            Robolectric.buildActivity(
                    MainActivity::class.java,
                    Intent(app, MainActivity::class.java),
                )
                .setup()
        var stopped = false
        fun dispatchWindowFocus(focused: Boolean) {
            val decor = activity.get().window.decorView
            decor.dispatchWindowFocusChanged(focused)
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                desktopOf(activity.get()).viewTreeObserver,
                "dispatchOnWindowFocusChange",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    Boolean::class.javaPrimitiveType,
                    focused,
                ),
            )
        }
        try {
            awaitCollection(advanceFrames = true) {
                services.collection.controller("saved")?.wantsOutput == true
            }
            val controller = checkNotNull(services.collection.controller("saved"))
            assertTrue("Desktop presents tile in foreground", controller.wantsOutput)
            assertTrue(controller.presentationForeground.value)

            // Heads-up notifications and pulling down the shade trigger window focus loss and
            // onPause without onStop: the workspace must stay in foreground past the hide grace
            // with wantsOutput and presentationForeground still true.
            dispatchWindowFocus(false)
            activity.pause()
            shadowOf(Looper.getMainLooper())
                .idleFor(
                    java.time.Duration.ofMillis(
                        com.tntmux.core.workspace.OutputVisibility.HIDDEN_GRACE_MILLIS + 1_000,
                    ),
                )
            assertTrue(
                "onPause without onStop must not background workspace",
                controller.wantsOutput,
            )
            assertTrue(controller.presentationForeground.value)
            assertSame(controller, services.collection.controller("saved"))

            activity.resume()
            dispatchWindowFocus(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(controller.wantsOutput)
            assertTrue(controller.presentationForeground.value)
            assertSame(controller, services.collection.controller("saved"))

            // Genuine onStop backgrounds the workspace immediately with zero grace.
            activity.pause().stop()
            stopped = true
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(
                "onStop must immediately background the workspace",
                controller.wantsOutput,
            )
            assertFalse(controller.presentationForeground.value)
        } finally {
            if (!stopped) activity.pause().stop()
            activity.destroy()
            services.collection.exit()
            awaitCollection { !services.collection.state.value.exiting }
        }
    }
}

@org.robolectric.annotation.Implements(android.net.ConnectivityManager::class)
class FailingConnectivityShadow : org.robolectric.shadows.ShadowConnectivityManager() {
    @org.robolectric.annotation.Implementation
    override fun registerDefaultNetworkCallback(
        callback: android.net.ConnectivityManager.NetworkCallback,
    ) {
        throw SecurityException("platform callback unavailable")
    }
}

@org.robolectric.annotation.Implements(android.net.ConnectivityManager::class)
class PhysicalFailingConnectivityShadow : org.robolectric.shadows.ShadowConnectivityManager() {
    @org.robolectric.annotation.Implementation
    override fun registerNetworkCallback(
        request: android.net.NetworkRequest,
        callback: android.net.ConnectivityManager.NetworkCallback,
    ) {
        throw SecurityException("too many callbacks")
    }

    @org.robolectric.annotation.Implementation
    override fun getAllNetworks(): Array<android.net.Network> =
        if (failSeed) throw SecurityException("no list") else super.getAllNetworks()

    companion object {
        var failSeed = false
    }
}

@org.robolectric.annotation.Implements(android.net.ConnectivityManager::class)
class VpnFailingConnectivityShadow : org.robolectric.shadows.ShadowConnectivityManager() {
    @org.robolectric.annotation.Implementation
    override fun registerNetworkCallback(
        request: android.net.NetworkRequest,
        callback: android.net.ConnectivityManager.NetworkCallback,
    ) {
        if (request.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN))
            throw SecurityException("too many callbacks")
        super.registerNetworkCallback(request, callback)
    }
}

/** The service tests' `Application`: each test hands it the graph its activity and service read. */
internal class WorkspaceTestApplication : android.app.Application(), AppGraphHost {
    override lateinit var graph: com.tntmux.AppGraph
    override lateinit var serviceGraph: WorkspaceServiceGraph

    /** Gives the activity and the service the one [graph]. */
    fun use(graph: com.tntmux.AppGraph) {
        this.graph = graph
        serviceGraph = graph
    }
}

/** The text of the service's foreground notification, as it last promoted itself. */
private fun foregroundText(service: Service): String? =
    shadowOf(service)
        .lastForegroundNotification
        ?.extras
        ?.getString(
            android.app.Notification.EXTRA_TEXT,
        )

/** The service's dump, called as `dumpsys activity service` calls it. */
private fun Service.dumpsys(args: Array<String>?): String =
    java.io
        .StringWriter()
        .also { text ->
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                this,
                "dump",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    java.io.FileDescriptor::class.java,
                    null,
                ),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    java.io.PrintWriter::class.java,
                    java.io.PrintWriter(text),
                ),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    Array<String>::class.java,
                    args,
                ),
            )
        }
        .toString()
