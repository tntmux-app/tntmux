package com.tntmux

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.toCoreHostConfig
import com.tntmux.core.data.HostRepository
import com.tntmux.core.discovery.DiscoveryService
import com.tntmux.core.keyvault.DeviceKeyAvailability
import com.tntmux.core.keyvault.DeviceKeyInfo
import com.tntmux.core.keyvault.DeviceKeys
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.secrets.PasswordRepository
import com.tntmux.core.secrets.TokenRepository
import com.tntmux.core.tmux.AppCredentials
import com.tntmux.feature.hosts.HostsViewModel
import com.tntmux.feature.keys.SshKeysViewModel
import com.tntmux.feature.sessions.SessionListScreen
import com.tntmux.feature.sessions.SessionListUiState
import com.tntmux.feature.sessions.SessionListViewModel
import com.tntmux.feature.sessions.SessionListViewModelFactory
import com.tntmux.ffi.CoreConfig
import com.tntmux.ffi.TntmuxCore
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser

private const val TEST_SOCKET = "tntmux-test"
private const val INITIAL_SESSION = "tntmux-alpha"
private const val REFRESH_SESSION = "tntmux-refresh"
private const val FALLBACK_HOST = "Fallback sentinel"
private const val CONNECTION_MESSAGE =
    "Could not reach this host. Check its address, port, and network connection."

@RunWith(AndroidJUnit4::class)
@LargeTest
class SessionListInstrumentationTest {
    @get:Rule val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun testProductionNavigationListsAndPullRefreshesHarness() {
        val host = harnessHost()
        val trustedPins = hostPins().readBytes()
        val services = instrumentation.targetContext.appGraph
        runBlocking { withContext(Dispatchers.IO) { services.hostRepository.upsert(host) } }

        openHostCollection(host)
        composeRule.onNodeWithText(host.displayName).assertIsDisplayed()
        composeRule
            .onNodeWithContentDescription("Open sessions for ${host.displayName}")
            .performClick()
        assertInitialSession()

        // The typed Navigation 3 route and its entry's ViewModel both survive an
        // actual Activity destruction/recreation.
        composeRule.activityRule.scenario.recreate()
        assertInitialSession()

        val core =
            TntmuxCore(
                CoreConfig(
                    knownHostsFiles = listOf(hostPins().absolutePath),
                    hostPinsFile = null,
                ),
            )
        try {
            // Its own core, which reaches the harness key through the app's credentials, as the
            // app's core does.
            core.setCredentialSource(AppCredentials(services.passwordRepository, services.sshKeys))
            val result = runBlocking {
                withContext(Dispatchers.IO) {
                    core.exec(
                        host.toCoreHostConfig(),
                        listOf(
                            "tmux",
                            "-L",
                            TEST_SOCKET,
                            "new-session",
                            "-d",
                            "-s",
                            REFRESH_SESSION,
                        ),
                    )
                }
            }
            assertEquals("out-of-band tmux creation failed", 0, result.exitCode)

            composeRule.onNodeWithContentDescription("Session list").performTouchInput {
                swipeDown()
            }
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(hasText(REFRESH_SESSION)).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(REFRESH_SESSION).assertIsDisplayed()
            assertArrayEquals(
                "successful list/refresh changed the deliberately seeded host_pins",
                trustedPins,
                hostPins().readBytes(),
            )
        } finally {
            runCatching { core.shutdown() }
            core.close()
        }

        composeRule.onNodeWithContentDescription("Back to hosts").performClick()
        composeRule.assertHostEditorStaysClosed()
        composeRule.onNodeWithText("Add host").assertIsDisplayed()
        composeRule
            .onNodeWithContentDescription("Open sessions for ${host.displayName}")
            .performClick()
        // The reopened route's entry lists the sessions afresh.
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodes(hasText(REFRESH_SESSION)).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(REFRESH_SESSION).assertIsDisplayed()

        // A restored/detail route never falls through to another host when
        // its catalog record disappears.
        val fallback =
            host.copy(
                id = "fallback-sentinel",
                displayName = FALLBACK_HOST,
                port = adjacentPort(host.port),
            )
        runBlocking {
            withContext(Dispatchers.IO) {
                services.hostRepository.upsert(fallback)
                services.hostRepository.delete(host.id)
            }
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasText("Host unavailable")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Host unavailable").assertIsDisplayed()
        assertTextAbsent(FALLBACK_HOST)
        assertTextAbsent(INITIAL_SESSION)
        composeRule.onNodeWithText("Back to hosts").performClick()
        composeRule.assertHostEditorStaysClosed()
        composeRule.onNodeWithText(FALLBACK_HOST).assertIsDisplayed()
        assertTextAbsent(host.displayName)

        assertBackupExcludesHostPins()
    }

    @Test
    fun testUntrustedHarnessFailsClosedThenTrustedRetryConnects() {
        val pins = hostPins()
        val before = pins.readBytes()
        val host = harnessHost()
        val services = instrumentation.targetContext.appGraph
        runBlocking { withContext(Dispatchers.IO) { services.hostRepository.upsert(host) } }

        openHostCollection(host)
        composeRule.onNodeWithText(host.displayName).assertIsDisplayed()
        composeRule
            .onNodeWithContentDescription("Open sessions for ${host.displayName}")
            .performClick()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodes(hasText("Host key mismatch")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Host key mismatch").assertIsDisplayed()
        composeRule.onNodeWithText("Host key settings").assertIsDisplayed()
        assertFalse(
            "untrusted host still displayed an indefinite loading indicator",
            composeRule
                .onAllNodes(hasContentDescription("Loading sessions"))
                .fetchSemanticsNodes()
                .isNotEmpty(),
        )
        assertTrue(
            "unsafe key-accept action was exposed",
            composeRule.onAllNodes(hasText("Pin & connect")).fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "unsafe continue action was exposed",
            composeRule.onAllNodes(hasText("Continue")).fetchSemanticsNodes().isEmpty(),
        )
        assertArrayEquals("failed verification changed host_pins", before, pins.readBytes())

        val trustedPinsPath =
            requireNotNull(InstrumentationRegistry.getArguments().getString("trustedHostPins")) {
                "trustedHostPins missing"
            }
        val trusted = File(trustedPinsPath).readBytes()
        pins.writeBytes(trusted)
        composeRule.onNodeWithContentDescription("Back to hosts").performClick()
        composeRule.assertHostEditorStaysClosed()
        composeRule
            .onNodeWithContentDescription("Open sessions for ${host.displayName}")
            .performClick()
        assertInitialSession()
        assertArrayEquals("successful trusted retry changed host_pins", trusted, pins.readBytes())
    }

    @Test
    fun testRefusedPortTerminatesWithoutSpinner() {
        val arguments = InstrumentationRegistry.getArguments()
        val refusedPort =
            requireNotNull(arguments.getString("refusedPort")) { "refusedPort missing" }.toInt()
        val pins = hostPins()
        val before = pins.readBytes()
        val host =
            harnessHost()
                .copy(
                    id = "refused-port",
                    displayName = "Refused port",
                    port = refusedPort,
                )
        val services = instrumentation.targetContext.appGraph
        runBlocking { withContext(Dispatchers.IO) { services.hostRepository.upsert(host) } }

        openHostCollection(host)
        composeRule.onNodeWithText(host.displayName).assertIsDisplayed()
        composeRule
            .onNodeWithContentDescription("Open sessions for ${host.displayName}")
            .performClick()
        assertConnectionFailureTerminates()
        assertArrayEquals("refused connection changed host_pins", before, pins.readBytes())
    }

    @Test
    fun testPullRefreshRetainsContentAndRejectsOverlappingGesture() {
        val host =
            SavedHost(
                id = "controlled-refresh",
                displayName = "Controlled Refresh",
                address = "example.invalid",
                port = 22,
                user = "tntmux",
            )
        val service = ControlledSessionService()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val viewModel =
            SessionListViewModel(
                host,
                service,
                scope,
                trustService = SessionListTestTrust,
                recoverConnections = ::unavailableSessionRecovery,
            )
        try {
            composeRule.setActivityContent {
                val state by viewModel.state.collectAsState()
                MaterialTheme {
                    Surface {
                        SessionListScreen(
                            host = host,
                            state = state,
                            onBack = {},
                            onRefresh = viewModel::refresh,
                            onRetry = viewModel::retry,
                            onDismissRefreshError = viewModel::dismissRefreshError,
                            trustUi = AppHostTrustUi,
                        )
                    }
                }
            }

            composeRule.waitUntil(5_000) { service.requests.size == 1 }
            service.requests[0].complete(listOf(controlledSummary(1u, INITIAL_SESSION)))
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodes(hasText(INITIAL_SESSION)).fetchSemanticsNodes().isNotEmpty()
            }

            val list = composeRule.onNodeWithContentDescription("Session list")
            list.performTouchInput { swipeDown() }
            composeRule.waitUntil(5_000) { service.requests.size == 2 }
            composeRule.onNodeWithText(INITIAL_SESSION).assertIsDisplayed()

            list.performTouchInput { swipeDown() }
            composeRule.waitForIdle()
            assertEquals("overlapping pull started a duplicate refresh", 2, service.requests.size)

            service.requests[1].complete(
                listOf(
                    controlledSummary(1u, INITIAL_SESSION),
                    controlledSummary(2u, REFRESH_SESSION),
                ),
            )
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodes(hasText(REFRESH_SESSION)).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(REFRESH_SESSION).assertIsDisplayed()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun testSameIdHostEditHidesRetainedContentUntilNewEndpointCompletes() {
        val original =
            SavedHost(
                id = "retained-host",
                displayName = "Retained Host",
                address = "old.invalid",
                port = 22,
                user = "old-user",
            )
        val edited =
            original.copy(
                address = "new.invalid",
                port = 2200,
                user = "edited-user",
            )
        val repository = ControlledHostRepository(original)
        val service = ControlledSessionService()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val hostsViewModel =
            HostsViewModel(
                repository,
                UnconfiguredTokenRepository,
                EmptyPasswordRepository,
                EmptyDiscoveryService,
                NoSessionListDeviceKeys,
                scope,
            )
        try {
            composeRule.setActivityContent {
                MaterialTheme {
                    Surface {
                        SessionListScreen(
                            host = edited,
                            state =
                                SessionListUiState.Content(
                                    host = original,
                                    sessions = listOf(controlledSummary(1u, "old-endpoint-card")),
                                ),
                            onBack = {},
                            onRefresh = {},
                            onRetry = {},
                            onDismissRefreshError = {},
                            trustUi = AppHostTrustUi,
                        )
                    }
                }
            }
            assertTextAbsent("old-endpoint-card")
            composeRule.onNodeWithContentDescription("Loading sessions").assertIsDisplayed()

            val services = instrumentation.targetContext.appGraph
            val sshKeys =
                SshKeysViewModel(
                    services.sshKeys,
                    { _, _, _ -> error("No key imports in this test") },
                    scope,
                )
            val requests = MutableSharedFlow<DesktopRequest>(extraBufferCapacity = 1)
            composeRule.setActivityContent {
                MaterialTheme {
                    Surface {
                        TntmuxNavigation(
                            hostsViewModel = hostsViewModel,
                            sessionViewModelFactory = { host ->
                                assertEquals("session list host id", original.id, host.id)
                                SessionListViewModelFactory(
                                    host,
                                    service,
                                    SessionListTestTrust,
                                    ::unavailableSessionRecovery,
                                )
                            },
                            sshKeysViewModel = sshKeys,
                            terminalService = services.terminalService,
                            onEnableNotifications = {},
                            collection = services.collection,
                            tilePicker = services.tilePicker,
                            desktopRequests = requests,
                        )
                    }
                }
            }
            // A tile's Another host… lists the hosts.
            composeRule.runOnIdle {
                check(requests.tryEmit(DesktopRequest.ChooseHost(retainedTile(original))))
            }

            composeRule.onNodeWithText(original.displayName).assertIsDisplayed()
            composeRule
                .onNodeWithContentDescription("Open sessions for ${original.displayName}")
                .performClick()
            composeRule.waitUntil(5_000) { service.requests.size == 1 }
            service.requests[0].complete(listOf(controlledSummary(1u, "old-endpoint-card")))
            composeRule.waitUntil(5_000) {
                composeRule
                    .onAllNodes(hasText("old-endpoint-card"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            // The open route's host moves to a new endpoint under the same id: its ViewModel drops
            // the old endpoint's sessions and lists the new one.
            runBlocking { repository.upsert(edited) }
            composeRule.waitUntil(5_000) { service.requests.size == 2 }
            assertEquals("replacement request host", edited, service.hosts[1])

            assertTextAbsent("old-endpoint-card")
            composeRule.onNodeWithContentDescription("Loading sessions").assertIsDisplayed()

            service.requests[1].complete(listOf(controlledSummary(2u, "new-endpoint-card")))
            composeRule.waitUntil(5_000) {
                composeRule
                    .onAllNodes(hasText("new-endpoint-card"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            composeRule.onNodeWithText("new-endpoint-card").assertIsDisplayed()
            assertTextAbsent("old-endpoint-card")
        } finally {
            scope.cancel()
        }
    }

    private fun retainedTile(host: SavedHost) =
        SavedTile(
            id = "retained-tile",
            hostId = host.id,
            hostFingerprint = "",
            sessionId = 1u,
            identity = SessionTargetIdentity(1u, 1u, 1u),
        )

    /**
     * Opens the Connections host list from the workspace drawer, which DesktopTestAccess.kt opens
     * on the desktop.
     */
    private fun openHostCollection(host: SavedHost) {
        composeRule.openWorkspaceMenu()
        composeRule
            .onNode(hasText("Connections") and androidx.compose.ui.test.hasClickAction())
            .performScrollTo()
            .performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasText(host.displayName)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun assertInitialSession() {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodes(hasText(INITIAL_SESSION)).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(INITIAL_SESSION).assertIsDisplayed()
        composeRule.onNodeWithText("2 windows • Detached").assertIsDisplayed()
        assertTrue(
            "created time was not rendered",
            composeRule
                .onAllNodes(hasText("Created ", substring = true))
                .fetchSemanticsNodes()
                .isNotEmpty(),
        )
    }

    private fun assertConnectionFailureTerminates() {
        composeRule.waitUntil(10_000) {
            composeRule
                .onAllNodes(hasText(CONNECTION_MESSAGE))
                .fetchSemanticsNodes()
                .isNotEmpty() &&
                composeRule.onAllNodes(hasText("Retry")).fetchSemanticsNodes().isNotEmpty() &&
                composeRule
                    .onAllNodes(hasContentDescription("Loading sessions"))
                    .fetchSemanticsNodes()
                    .isEmpty()
        }
        composeRule.onNodeWithText(CONNECTION_MESSAGE).assertIsDisplayed()
        composeRule.onNodeWithText("Retry").assertIsDisplayed()
    }

    private fun assertTextAbsent(text: String) {
        composeRule.waitForIdle()
        assertTrue(
            "unexpected text node: $text",
            composeRule.onAllNodes(hasText(text)).fetchSemanticsNodes().isEmpty(),
        )
    }

    private fun harnessHost(): SavedHost {
        val arguments = InstrumentationRegistry.getArguments()
        val port =
            requireNotNull(arguments.getString("harnessPort")) { "harnessPort missing" }.toInt()
        val identity =
            requireNotNull(arguments.getString("harnessIdentity")) { "harnessIdentity missing" }
        check(File(identity).isFile) { "the harness identity is missing" }
        check(hostPins().isFile) { "the harness host_pins is missing" }
        return SavedHost(
            id = "sessions-harness",
            displayName = "Sessions harness",
            // The emulator's host loopback, or a device's adb reverse (run-device-tests.sh).
            address = arguments.getString("harnessAddress") ?: "10.0.2.2",
            port = port,
            user = "tntmux",
            authFlavor = AuthFlavor.SSH_KEY,
            keyId = importHarnessKey(identity),
        )
    }

    private fun adjacentPort(port: Int): Int = if (port < 65_535) port + 1 else port - 1

    private fun hostPins(): File = instrumentation.targetContext.filesDir.resolve("host_pins")

    private fun assertBackupExcludesHostPins() {
        val modern = exclusions(R.xml.data_extraction_rules).filter { it.path == "host_pins" }
        val legacy = exclusions(R.xml.backup_rules).filter { it.path == "host_pins" }
        assertEquals(
            "modern cloud/device host_pins exclusions",
            listOf(
                BackupExclusion("cloud-backup", "file", "host_pins"),
                BackupExclusion("device-transfer", "file", "host_pins"),
            ),
            modern,
        )
        assertEquals(
            "legacy host_pins exclusion",
            listOf(BackupExclusion("full-backup-content", "file", "host_pins")),
            legacy,
        )
    }

    private fun exclusions(resource: Int): List<BackupExclusion> {
        val parser = instrumentation.targetContext.resources.getXml(resource)
        return try {
            var section: String? = null
            buildList {
                while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                    when (parser.eventType) {
                        XmlPullParser.START_TAG ->
                            when (parser.name) {
                                "cloud-backup",
                                "device-transfer",
                                "full-backup-content" -> section = parser.name
                                "exclude" ->
                                    add(
                                        BackupExclusion(
                                            section =
                                                requireNotNull(section) {
                                                    "exclude outside backup section"
                                                },
                                            domain = parser.getAttributeValue(null, "domain"),
                                            path = parser.getAttributeValue(null, "path"),
                                        ),
                                    )
                            }
                        XmlPullParser.END_TAG -> if (parser.name == section) section = null
                    }
                    parser.next()
                }
            }
        } finally {
            parser.close()
        }
    }
}

private data class BackupExclusion(
    val section: String,
    val domain: String?,
    val path: String?,
)

private class ControlledSessionService : SessionService {
    val requests = CopyOnWriteArrayList<CompletableDeferred<List<SessionSummary>>>()
    val hosts = CopyOnWriteArrayList<SavedHost>()

    override suspend fun listSessions(host: SavedHost): List<SessionSummary> {
        val request = CompletableDeferred<List<SessionSummary>>()
        hosts += host
        requests += request
        return request.await()
    }
}

private class ControlledHostRepository(initial: SavedHost) : HostRepository {
    private val mutableCatalog = MutableStateFlow(HostCatalog(hosts = listOf(initial)))
    override val catalog: Flow<HostCatalog> = mutableCatalog

    override suspend fun snapshot(): HostCatalog = mutableCatalog.value

    override suspend fun upsert(host: SavedHost) {
        mutableCatalog.value =
            mutableCatalog.value.copy(
                hosts = mutableCatalog.value.hosts.filterNot { it.id == host.id } + host,
            )
    }

    override suspend fun delete(id: String) {
        mutableCatalog.value =
            mutableCatalog.value.copy(hosts = mutableCatalog.value.hosts.filterNot { it.id == id })
    }

    override suspend fun setFavorite(
        id: String,
        favorite: Boolean,
    ) {
        mutableCatalog.value =
            mutableCatalog.value.copy(
                hosts =
                    mutableCatalog.value.hosts.map { host ->
                        if (host.id == id) host.copy(favorite = favorite) else host
                    },
            )
    }
}

private object UnconfiguredTokenRepository : TokenRepository {
    override val configured: Flow<Boolean> = MutableStateFlow(false)

    override suspend fun readToken(): String? = null

    override suspend fun saveToken(token: String) = Unit

    override suspend fun clearToken() = Unit
}

private object EmptyDiscoveryService : DiscoveryService {
    override suspend fun discover(token: String) =
        emptyList<com.tntmux.core.discovery.DeviceSuggestion>()
}

private object EmptyPasswordRepository : PasswordRepository {
    override suspend fun readPassword(hostId: String): String? = null

    override suspend fun savePassword(
        hostId: String,
        password: String,
    ) = Unit

    override suspend fun clearPassword(hostId: String) = Unit
}

/** The device key is the host editor's own concern; these cases never make one. */
private object NoSessionListDeviceKeys : DeviceKeys {
    override suspend fun publicDeviceKey() = DeviceKeyAvailability.Unavailable

    override val savedDeviceKey: kotlinx.coroutines.flow.Flow<DeviceKeyInfo?> =
        kotlinx.coroutines.flow.flowOf(null)
}

private fun controlledSummary(
    id: ULong,
    name: String,
): SessionSummary = SessionSummary(id, name, 1u, 0u, "1970-01-01T00:00:00Z")
