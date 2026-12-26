package com.tntmux

import android.content.Context
import android.net.ConnectivityManager
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.TmuxClientService
import com.tntmux.core.connections.TmuxTargetService
import com.tntmux.core.data.DataStoreHostRepository
import com.tntmux.core.data.HostRepository
import com.tntmux.core.data.WorkspaceStores
import com.tntmux.core.discovery.DiscoveryService
import com.tntmux.core.discovery.TailscaleApiDiscovery
import com.tntmux.core.keyvault.FfiPrivateKeyImporter
import com.tntmux.core.keyvault.SshKeyVault
import com.tntmux.core.keyvault.androidSshKeyVault
import com.tntmux.core.model.SavedHost
import com.tntmux.core.secrets.DataStoreTokenRepository
import com.tntmux.core.secrets.PasswordRepository
import com.tntmux.core.secrets.TokenRepository
import com.tntmux.core.tmux.AppCredentials
import com.tntmux.core.tmux.FfiSessionService
import com.tntmux.core.tmux.FfiTerminalService
import com.tntmux.core.workspace.CollectionCoordinator
import com.tntmux.core.workspace.ExitBarrier
import com.tntmux.core.workspace.TailscaleSignIns
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalService
import com.tntmux.core.workspace.TileReconnector
import com.tntmux.core.workspace.WorkspaceCoordinator
import com.tntmux.diagnostics.AndroidEnergyPlatform
import com.tntmux.diagnostics.CrashStore
import com.tntmux.diagnostics.EnergyRecorder
import com.tntmux.diagnostics.EnergyStore
import com.tntmux.diagnostics.SupportDiagnostics
import com.tntmux.diagnostics.coreSnapshots
import com.tntmux.diagnostics.parseSentryDsn
import com.tntmux.feature.desktop.TilePicker
import com.tntmux.feature.desktop.TileRates
import com.tntmux.feature.hosts.HostsViewModel
import com.tntmux.feature.keys.SshKeysViewModel
import com.tntmux.feature.sessions.SessionListViewModelFactory
import com.tntmux.ffi.CoreConfig
import com.tntmux.ffi.TntmuxCore
import com.tntmux.programs.Programs
import com.tntmux.terminal.engine.TermlibTerminalEngineFactory
import com.tntmux.terminal.termlib.TerminalFrameRateBoost
import com.tntmux.terminal.termlib.TerminalOutputPacing
import com.tntmux.terminal.termlib.TerminalRenderTotals
import java.io.File
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

/**
 * The app's object graph: its stores, its core, its coordinators, and the services that read them.
 * [TntmuxApplication] builds one per process. Its work runs in two scopes, children of [parent].
 */
internal class AppGraph(
    context: Context,
    parent: Job,
    crashStore: CrashStore =
        CrashStore(File(context.applicationContext.noBackupFilesDir, "crashes")),
    coreFactory: (CoreConfig) -> TntmuxCore,
) : WorkspaceServiceGraph {
    /** The stores' and the key vault's work, on I/O threads. */
    private val applicationScope = CoroutineScope(SupervisorJob(parent) + Dispatchers.IO)

    /** The coordinators', the picker's and the reconnector's work, on the main thread. */
    private val mainScope = CoroutineScope(SupervisorJob(parent) + Dispatchers.Main.immediate)

    val hostRepository: HostRepository =
        DataStoreHostRepository.create(context.applicationContext, applicationScope)
    private val secretRepository: DataStoreTokenRepository =
        DataStoreTokenRepository.create(context.applicationContext, applicationScope)
    val tokenRepository: TokenRepository = secretRepository
    val passwordRepository: PasswordRepository = secretRepository
    /**
     * The device key and the imported keys. Each is in the Keystore or encrypted with a Keystore
     * key.
     */
    val sshKeys: SshKeyVault = androidSshKeyVault(context, applicationScope)
    val discoveryService: DiscoveryService = TailscaleApiDiscovery()
    /** Tailscale check-mode links of connections waiting for a browser sign-in. */
    private val signIns = TailscaleSignIns()
    private val coreInstance =
        lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            coreFactory(
                    CoreConfig(
                        knownHostsFiles = emptyList(),
                        hostPinsFile =
                            context.applicationContext.filesDir.resolve("host_pins").absolutePath,
                    ),
                )
                .also {
                    it.setSignInListener(signIns)
                    it.setCredentialSource(AppCredentials(passwordRepository, sshKeys))
                }
        }
    val core: TntmuxCore by coreInstance

    private val diagnosticsExecutor: Executor by lazy {
        Executors.newSingleThreadExecutor { task ->
            Thread(task, "tntmux-energy").apply { isDaemon = true }
        }
    }

    /** On-device crash store coordinator sharing the single `tntmux-energy` background thread. */
    val crashes: AppCrashCoordinator by lazy {
        AppCrashCoordinator(
            appContext = context.applicationContext,
            store = crashStore,
            executor = diagnosticsExecutor,
            sentryDsn = parseSentryDsn(context.getString(R.string.tntmux_sentry_dsn)),
            initialAutoSend = null,
            uploadScope = applicationScope,
        )
    }

    /**
     * Always-on energy counters (docs/energy.md, "Constraints"); one worker thread, idle unless an
     * event arrives.
     */
    override val energy: EnergyRecorder by lazy {
        EnergyRecorder(
                EnergyStore(File(context.applicationContext.filesDir, "diagnostics/energy.json")),
                AndroidEnergyPlatform(context.applicationContext),
                core = coreSnapshots(coreInstance),
                executor = diagnosticsExecutor,
                breadcrumbs = SupportDiagnostics.ring,
            )
            .also { recorder ->
                TerminalRenderTotals.displayRateListener = recorder::displayRate
                TerminalRenderTotals.frameListener = recorder::frameDrawn
                TerminalFrameRateBoost.listener = recorder::frameRateBoost
                TerminalOutputPacing.listener = recorder::outputCap
                recorder.outputCap(TerminalOutputPacing.maxOutputFps)
            }
    }
    private val ffiSessions: FfiSessionService by lazy {
        FfiSessionService(coreFactory = { core })
    }
    val sessionService: SessionService by lazy { workspace.ownSessionService(ffiSessions) }
    val targetService: TmuxTargetService by lazy { workspace.ownTargetService(ffiSessions) }
    val clientService: TmuxClientService by lazy { workspace.ownClientService(ffiSessions) }

    override val tileRates: TileRates = TileRates()

    /** One "+" picker per app: actions outlive picker screens and activity recreation. */
    val tilePicker: TilePicker by lazy {
        TilePicker(context.resources, collection, targetService, mainScope)
    }
    /**
     * One reconnect sheet's work per app, as the picker's: a choice outlives the desktop hiding.
     */
    val tileReconnector: TileReconnector by lazy {
        TileReconnector(collection, sessionService, targetService, mainScope)
    }
    /** One configuration transfer controller per app: outlives rotation and Back navigation. */
    val configTransfer: AppConfigTransferController by lazy {
        AppConfigTransferController(
            collection,
            context.applicationContext.contentResolver,
            mainScope,
        )
    }
    /** The collection's Exit write, which the workspace waits for before it reports idle. */
    private val exitBarrier = ExitBarrier()
    /**
     * The program plugins that every tile's panes choose from (docs/program-plugins.md), which each
     * tile's Program… dialog lists.
     */
    private val plugins = Programs.all
    override val workspace: WorkspaceCoordinator by lazy {
        WorkspaceCoordinator(
            FfiTerminalService(core, signIns.links),
            mainScope,
            startService = { epoch ->
                WorkspaceService.start(context.applicationContext, epoch)
            },
            network =
                AndroidWorkspaceNetwork(
                    context.getSystemService(ConnectivityManager::class.java),
                ) {
                    energy.network(it)
                },
            hostCatalog = hostRepository.catalog,
            energy = energy,
            exitBarrier = exitBarrier,
            createController = { host, sessionId, target, owner, energy, service, scope ->
                TerminalController(
                    host,
                    sessionId,
                    target,
                    owner,
                    energy,
                    service,
                    TermlibTerminalEngineFactory,
                    plugins,
                    scope,
                )
            },
        )
    }
    val terminalService: TerminalService
        get() = workspace.terminalService

    override val collection: CollectionCoordinator by lazy {
        val stores =
            WorkspaceStores.create(
                File(context.applicationContext.filesDir, "datastore/collection.json"),
                applicationScope,
            )
        CollectionCoordinator(
                stores.collection,
                stores.preferences,
                hostRepository,
                workspace,
                mainScope,
                exitBarrier,
                clients = clientService,
                sessions = sessionService,
                onReplaceHostsRetained = { retainedIds ->
                    passwordRepository.retainPasswords(retainedIds)
                },
            )
            .also { coordinator ->
                combine(
                        workspace.state.map { it.phase.name.lowercase(Locale.ROOT) },
                        coordinator.state.map { it.saved?.tiles?.size ?: 0 },
                    ) { phase, tiles ->
                        phase to tiles
                    }
                    .distinctUntilChanged()
                    .onEach { (phase, tiles) -> crashes.onWorkspaceStateChanged(phase, tiles) }
                    .launchIn(applicationScope)
                coordinator.settings.state
                    .filter { it.loaded || it.error != null }
                    .map { if (it.loaded) it.preferences.autoSendCrashReports else false }
                    .distinctUntilChanged()
                    .onEach { crashes.onAutoSendPreferenceChanged(it) }
                    .launchIn(applicationScope)
            }
    }
}

internal fun hostsViewModelFactory(services: AppGraph): ViewModelProvider.Factory =
    viewModelFactory {
        initializer {
            HostsViewModel(
                services.hostRepository,
                services.tokenRepository,
                services.passwordRepository,
                services.discoveryService,
                services.sshKeys,
                CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            )
        }
    }

internal fun sshKeysViewModelFactory(services: AppGraph): ViewModelProvider.Factory =
    viewModelFactory {
        initializer {
            SshKeysViewModel(
                services.sshKeys,
                FfiPrivateKeyImporter(services.sshKeys),
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            )
        }
    }

internal fun sessionListViewModelFactory(
    services: AppGraph,
    host: SavedHost,
): ViewModelProvider.Factory =
    SessionListViewModelFactory(
        host,
        services.sessionService,
        services.terminalService,
        services.terminalService::suspendConnections,
    )
