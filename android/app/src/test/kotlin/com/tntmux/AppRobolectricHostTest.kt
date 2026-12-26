package com.tntmux

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.lifecycle.ViewModelProvider
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.TmuxTargetService
import com.tntmux.core.discovery.DeviceSuggestion
import com.tntmux.core.discovery.DiscoveryService
import com.tntmux.core.keyvault.DeviceKeyAvailability
import com.tntmux.core.keyvault.DeviceKeyInfo
import com.tntmux.core.keyvault.DeviceKeys
import com.tntmux.core.keyvault.ImportedSshKey
import com.tntmux.core.keyvault.PrivateKeyImporter
import com.tntmux.core.keyvault.SshKeyCatalog
import com.tntmux.core.model.HostDraft
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.secrets.PasswordRepository
import com.tntmux.core.secrets.TokenRepository
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.testing.SessionListTestTrust
import com.tntmux.core.testing.session
import com.tntmux.core.testing.unavailableSessionRecovery
import com.tntmux.core.ui.UiMessage
import com.tntmux.core.workspace.RecoveryPolicy
import com.tntmux.feature.desktop.TilePicker
import com.tntmux.feature.hosts.HostsScreen
import com.tntmux.feature.hosts.HostsUiState
import com.tntmux.feature.hosts.HostsViewModel
import com.tntmux.feature.hosts.SaveResult
import com.tntmux.feature.keys.KeyImportActions
import com.tntmux.feature.keys.SshKeysUi
import com.tntmux.feature.keys.SshKeysViewModel
import com.tntmux.feature.sessions.SessionListScreen
import com.tntmux.feature.sessions.SessionListUiState
import com.tntmux.feature.sessions.SessionListViewModelFactory
import com.tntmux.ffi.SessionSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import org.robolectric.RuntimeEnvironment

abstract class AppRobolectricHostTest : DesktopComposeHostTest() {
    internal inner class SavedNavigationFixture(
        saved: SavedCollection,
        native: Boolean = false,
        transformSnapshot: (SessionSnapshot) -> SessionSnapshot = { it },
        clock: (() -> Long)? = null,
        policy: RecoveryPolicy? = null,
        presented: Boolean = false,
    ) : SavedWorkspaceFixture(saved, native, transformSnapshot, clock, policy, presented) {
        val hosts =
            HostsViewModel(
                repository,
                object : TokenRepository {
                    override val configured = MutableStateFlow(false)

                    override suspend fun readToken(): String? = null

                    override suspend fun saveToken(token: String) = Unit

                    override suspend fun clearToken() = Unit
                },
                object : PasswordRepository {
                    override suspend fun readPassword(hostId: String): String? = null

                    override suspend fun savePassword(hostId: String, password: String) = Unit

                    override suspend fun clearPassword(hostId: String) = Unit
                },
                object : DiscoveryService {
                    override suspend fun discover(token: String) = emptyList<DeviceSuggestion>()
                },
                object : DeviceKeys {
                    override suspend fun publicDeviceKey() = DeviceKeyAvailability.Unavailable

                    override val savedDeviceKey =
                        kotlinx.coroutines.flow.flowOf<DeviceKeyInfo?>(null)
                },
                tasks,
            )
        val keys =
            object : SshKeyCatalog {
                override val importedKeys = MutableStateFlow(emptyList<ImportedSshKey>())

                override suspend fun delete(keyId: String) = error("No deletes in navigation tests")
            }
        val sshKeys =
            SshKeysViewModel(
                keys,
                PrivateKeyImporter { _, _, _ -> error("No imports in navigation tests") },
                scope = tasks,
            )
        val restoration =
            StateRestorationTester(
                object : ComposeContentTestRule, ComposeTestRule by compose {
                    override fun setContent(content: @Composable () -> Unit) {
                        this@AppRobolectricHostTest.content(content)
                    }
                },
            )

        fun render(
            sessions: SessionService = SessionService {
                listOf(
                    session().copy(displayName = "session-42"),
                    session(43u).copy(displayName = "session-43"),
                )
            },
            targets: TmuxTargetService = PickerTargets(),
            energy: com.tntmux.diagnostics.EnergyRecorder? = null,
            serviceForeground: () -> Boolean = { false },
            crashes: AppCrashCoordinator? = null,
            onOpenedCollection: (() -> Unit)? = null,
        ) {
            // One picker and transfer controller per fixture render, outside composition, like the
            // app-owned ones.
            val picker =
                TilePicker(RuntimeEnvironment.getApplication().resources, owner, targets, tasks)
            val configTransfer =
                AppConfigTransferController(
                    owner,
                    RuntimeEnvironment.getApplication().contentResolver,
                    tasks,
                )
            val sessionViewModelFactory: (SavedHost) -> ViewModelProvider.Factory = { selected ->
                SessionListViewModelFactory(
                    selected,
                    sessions,
                    SessionListTestTrust,
                    ::unavailableSessionRecovery,
                )
            }
            val onDesktopShown: (Boolean) -> Unit = { desktopRoutes += if (it) 1 else -1 }
            val onEnableNotifications: () -> Unit = { notificationTaps++ }
            val onReopenDrawer: () -> Unit = { drawerReopens++ }
            restoration.setContent {
                MaterialTheme {
                    val granted = notificationsGranted.value
                    val openRequest = notificationOpenRequest.intValue
                    if (onOpenedCollection == null) {
                        TntmuxNavigation(
                            hosts,
                            sessionViewModelFactory,
                            sshKeysViewModel = sshKeys,
                            terminalService = service,
                            collection = owner,
                            tilePicker = picker,
                            notificationOpenRequest = openRequest,
                            notificationsGranted = granted,
                            onEnableNotifications = onEnableNotifications,
                            onDesktopShown = onDesktopShown,
                            onReopenDrawer = onReopenDrawer,
                            desktopRequests = desktopRequests,
                            energy = energy,
                            serviceForeground = serviceForeground,
                            crashes = crashes,
                            configTransfer = configTransfer,
                        )
                    } else {
                        TntmuxNavigation(
                            hosts,
                            sessionViewModelFactory,
                            sshKeysViewModel = sshKeys,
                            terminalService = service,
                            collection = owner,
                            tilePicker = picker,
                            notificationOpenRequest = openRequest,
                            notificationsGranted = granted,
                            onEnableNotifications = onEnableNotifications,
                            onOpenedCollection = onOpenedCollection,
                            onDesktopShown = onDesktopShown,
                            onReopenDrawer = onReopenDrawer,
                            desktopRequests = desktopRequests,
                            energy = energy,
                            serviceForeground = serviceForeground,
                            crashes = crashes,
                            configTransfer = configTransfer,
                        )
                    }
                }
            }
            // An exited workspace stays offline only through a navigation-only entry; a
            // deliberate entry reconnects it.
            compose.runOnIdle { owner.foregroundEntry(deliberate = repo.saved.autoResume) }
        }

        // Match MainActivity: navigation transitions can compose two desktop routes at once.
        @Volatile private var desktopRoutes = 0
        /** Whether any collection route, which the desktop draws, is on screen. */
        val desktopShown: Boolean
            get() = desktopRoutes > 0

        /**
         * Whether Android shows notifications, as the activity says; and the routes' banner's taps.
         */
        val notificationsGranted = androidx.compose.runtime.mutableStateOf(true)
        val notificationOpenRequest = androidx.compose.runtime.mutableIntStateOf(0)
        var notificationTaps = 0
        var drawerReopens = 0
        private val desktopRequests =
            kotlinx.coroutines.flow.MutableSharedFlow<DesktopRequest>(extraBufferCapacity = 4)

        /**
         * Sends what the desktop's drawer and sheets ask the routes for, such as Connections or
         * Settings.
         */
        fun request(request: DesktopRequest) = compose.runOnIdle {
            check(desktopRequests.tryEmit(request))
        }

        fun back() = compose.runOnIdle { activity.get().onBackPressedDispatcher.onBackPressed() }
    }

    internal fun hosts(
        initial: HostsUiState,
        onOpen: (SavedHost) -> Unit = { error("Unexpected session route") },
        onSettings: ((SavedHost) -> Unit)? = null,
        onFavorite: (SavedHost) -> Unit = { error("Unexpected favorite") },
        onDiscover: () -> Unit = { error("Unexpected discovery") },
        onDismiss: () -> Unit = { error("Unexpected dismissal") },
        onSave: suspend (HostDraft) -> SaveResult = { error("Unexpected save") },
        onDelete: suspend (SavedHost) -> SaveResult = { error("Unexpected delete") },
        onSaveToken: suspend (String) -> SaveResult = { error("Unexpected token save") },
        onClearToken: suspend () -> SaveResult = { error("Unexpected token removal") },
        onDeviceKey: suspend () -> String? = { null },
        onNotice: (UiMessage) -> Unit = { error("Unexpected notice") },
        keys: MutableState<SshKeysUi> = mutableStateOf(SshKeysUi()),
        keyImport: KeyImportActions? = null,
    ): MutableState<HostsUiState> {
        val state = mutableStateOf(initial)
        content {
            MaterialTheme {
                HostsScreen(
                    state.value,
                    { error("Unexpected retry") },
                    onSave,
                    onFavorite,
                    onDelete,
                    onDiscover,
                    onSaveToken,
                    onClearToken,
                    onDismiss,
                    onOpen,
                    onSettings,
                    onDeviceKey,
                    onNotice,
                    importedKeyIds = keys.value.keys.mapTo(HashSet()) { it.id },
                    keyPicker = appHostKeyPicker(keys.value, keyImport),
                )
            }
        }
        return state
    }

    internal fun sessions(
        initial: SessionListUiState,
        calls: MutableList<String>,
        opened: MutableList<SessionSummary>,
        onOpen: MutableState<(SessionSummary) -> Unit> = mutableStateOf({ opened += it }),
    ): MutableState<SessionListUiState> {
        val state = mutableStateOf(initial)
        content {
            MaterialTheme {
                SessionListScreen(
                    host = alpha,
                    state = state.value,
                    onBack = { calls += "back" },
                    onRefresh = { calls += "refresh" },
                    onRetry = { calls += "retry" },
                    onDismissRefreshError = { calls += "dismiss" },
                    onOpenSession = onOpen.value,
                    onAcceptHostKey = { calls += "accept" },
                    onCancelHostKey = { calls += "cancel" },
                    onHostSettings = { calls += "settings" },
                    trustUi = AppHostTrustUi,
                )
            }
        }
        return state
    }
}
