package com.tntmux

import android.util.Base64
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.datastore.core.DataStoreFactory
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.toCoreHostConfig
import com.tntmux.core.data.DataStoreHostRepository
import com.tntmux.core.data.HostCatalogCodec
import com.tntmux.core.data.HostCatalogSerializer
import com.tntmux.core.data.HostRepository
import com.tntmux.core.discovery.DeviceSuggestion
import com.tntmux.core.discovery.DiscoveryFailure
import com.tntmux.core.discovery.DiscoveryService
import com.tntmux.core.keyvault.DEVICE_KEY_ID
import com.tntmux.core.keyvault.DeviceKeyAvailability
import com.tntmux.core.keyvault.DeviceKeyInfo
import com.tntmux.core.keyvault.DeviceKeys
import com.tntmux.core.keyvault.KeyStorage
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.BAR_COLOR_PROBLEM
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedHost
import com.tntmux.core.secrets.PasswordRepository
import com.tntmux.core.secrets.SecretSettingsCodec
import com.tntmux.core.secrets.TokenRepository
import com.tntmux.core.tmux.AppCredentials
import com.tntmux.core.tmux.FfiSessionService
import com.tntmux.core.tmux.FfiTerminalService
import com.tntmux.core.ui.UiMessage
import com.tntmux.diagnostics.EnergyLedger
import com.tntmux.diagnostics.EnergyStore
import com.tntmux.diagnostics.ForegroundCpu
import com.tntmux.feature.hostkeys.HostPinsScreen
import com.tntmux.feature.hosts.HostsScreen
import com.tntmux.feature.hosts.HostsUiState
import com.tntmux.feature.hosts.HostsViewModel
import com.tntmux.feature.hosts.SaveResult
import com.tntmux.feature.keys.SshKeysUi
import com.tntmux.ffi.CoreConfig
import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.KeyHolding
import com.tntmux.ffi.SavedKey
import com.tntmux.ffi.TntmuxCore
import com.tntmux.ffi.TntmuxException
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val TEST_HOST_NAME = "Process Death Host"
private const val TEST_HOST_ADDRESS = "process-death.tail123.ts.net"
private const val SECRET_VALUE = "tskey-api-instrumentation-plaintext"
private const val TRANSIENT_SUGGESTION_NAME = "Transient Suggestion"
private const val TRANSIENT_SUGGESTION_ADDRESS = "transient.tail123.ts.net"
private const val ACCEPTED_SUGGESTION_NAME = "Accepted Suggestion"
private const val ACCEPTED_SUGGESTION_ADDRESS = "accepted.tail123.ts.net"
private const val SUGGESTION_STORE = "datastore/test-suggestion-hosts.json"
private const val PILOT_HOST_NAME = "Pilot Host"
private const val PILOT_HOST_ADDRESS = "pilot.invalid"
private const val PASSWORD_SIGN_IN = "Password (device key tried first)"
private const val BAR_COLOR_STORE = "datastore/pilot-bar-color-hosts.json"

@RunWith(AndroidJUnit4::class)
@LargeTest
class HostsPersistenceInstrumentationTest {
    @get:Rule val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun testAddHostRendersAndEncryptsToken() {
        openHostCollection()
        composeRule.onNodeWithText("Add host").performClick()
        composeRule.onNode(hasSetTextAction() and hasText("Name")).performTextInput(TEST_HOST_NAME)
        composeRule
            .onNode(hasSetTextAction() and hasText("Host or MagicDNS name"))
            .performTextInput(TEST_HOST_ADDRESS)
        composeRule.onNode(hasSetTextAction() and hasText("SSH user")).performTextInput("tntmux")
        composeRule.onNodeWithText("Save").performClick()
        assertVisibleText(TEST_HOST_NAME, favorite = false)
        composeRule
            .onNodeWithContentDescription("More options for $TEST_HOST_NAME")
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithText("Favorite").performClick()
        assertVisibleText(TEST_HOST_NAME, favorite = true)

        composeRule.onNodeWithText("Add host").performClick()
        composeRule
            .onNode(hasSetTextAction() and hasText("Name"))
            .performTextInput("Draft retained")
        composeRule
            .onNode(hasSetTextAction() and hasText("Host or MagicDNS name"))
            .performTextInput(TEST_HOST_ADDRESS)
        composeRule.onNode(hasSetTextAction() and hasText("SSH user")).performTextInput("tntmux")
        composeRule.onNodeWithText("Save").performClick()
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodes(hasText("A host with this address, port, and user already exists"))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNode(hasSetTextAction() and hasText("Draft retained")).assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").performClick()

        composeRule.onNodeWithText("API token").performClick()
        val tokenField = composeRule.onNode(hasSetTextAction() and hasText("API token"))
        tokenField.performTextInput(SECRET_VALUE)
        // The token field is deliberately unmasked: what you type is what you see. Protection lives
        // at rest (the DataStore ciphertext assertion below) and in the IME contract
        // (`KeyboardType.Password` with autocorrect off), not in display masking.
        tokenField.assert(hasText(SECRET_VALUE))
        composeRule.onNodeWithText("Save").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasText("API token ✓")).fetchSemanticsNodes().isNotEmpty()
        }
        val secretFile = instrumentation.targetContext.filesDir.resolve("datastore/secrets.json")
        composeRule.waitUntil(5_000) { secretFile.isFile }
        val bytes = secretFile.readBytes()
        assertFalse(
            "plaintext token reached DataStore",
            bytes.toString(Charsets.UTF_8).contains(SECRET_VALUE),
        )

        composeRule.onNodeWithText("API token ✓").performClick()
        composeRule.onNodeWithText("Clear").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasText("API token ✓")).fetchSemanticsNodes().isEmpty()
        }
        composeRule.waitUntil(5_000) {
            runCatching {
                    SecretSettingsCodec.decode(secretFile.readBytes()).token == null
                }
                .getOrDefault(false)
        }
        assertNull(
            "clear left encrypted token in DataStore",
            SecretSettingsCodec.decode(secretFile.readBytes()).token,
        )
    }

    @Test
    fun testRestoredHostRenders() {
        openHostCollection()
        assertVisibleText(TEST_HOST_NAME, favorite = true)
    }

    /**
     * Besides discovery's states, it takes a host through its whole edit cycle in the real view
     * model, and proves the native core's offline contracts on Android
     * ([proveTheHostCycleAndTheOfflineCore]).
     */
    @Test
    fun testDiscoveryStatesTerminateAndDuplicateKeysRender() {
        settleTheAppsStart()
        val collisionHost =
            SavedHost(
                id = "one.tail.ts.net",
                displayName = "Configured Host",
                address = "configured.tail.ts.net",
                user = "tntmux",
            )
        val hosts = InstrumentationHostRepository(HostCatalog(hosts = listOf(collisionHost)))
        val tokens = InstrumentationTokenRepository()
        val discovery = InstrumentationDiscovery()
        val viewModelScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val viewModel =
            HostsViewModel(
                hosts,
                tokens,
                InstrumentationPasswordRepository,
                discovery,
                NoDeviceKeys,
                viewModelScope,
            )
        try {
            composeRule.setActivityContent {
                val state by viewModel.state.collectAsState()
                MaterialTheme {
                    Surface {
                        HostsScreen(
                            state = state,
                            onRetry = viewModel::retryLoad,
                            onSubmitHost = viewModel::submitHost,
                            onToggleFavorite = viewModel::toggleFavorite,
                            onDeleteHost = viewModel::deleteHost,
                            onDiscover = viewModel::discover,
                            onSaveToken = viewModel::saveToken,
                            onClearToken = viewModel::clearToken,
                            onDismissNotice = viewModel::dismissNotice,
                            keyPicker = appHostKeyPicker(SshKeysUi(), null),
                        )
                    }
                }
            }

            composeRule.onNodeWithText("Discover").performClick()
            composeRule
                .onNodeWithText("Configure an API token to discover devices.")
                .assertIsDisplayed()
            assertNoContentDescription("Discovering tailnet devices")

            composeRule.onNodeWithText("Settings").performClick()
            composeRule
                .onNode(hasSetTextAction() and hasText("API token"))
                .performTextInput("instrumentation-token")
            composeRule.onNodeWithText("Save").performClick()
            composeRule.onNodeWithText("API token ✓").assertIsDisplayed()

            discovery.result =
                listOf(
                    DeviceSuggestion(
                        "duplicate",
                        "Suggestion One",
                        "one.tail.ts.net",
                        "linux",
                        emptyList(),
                    ),
                    DeviceSuggestion(
                        "duplicate",
                        "Suggestion Two",
                        "two.tail.ts.net",
                        "linux",
                        emptyList(),
                    ),
                )
            composeRule.onNodeWithText("Discover").performClick()
            composeRule
                .onNodeWithContentDescription("Suggested host Suggestion One at one.tail.ts.net")
                .performScrollTo()
                .assertIsDisplayed()
            composeRule
                .onNodeWithContentDescription("Suggested host Suggestion Two at two.tail.ts.net")
                .performScrollTo()
                .assertIsDisplayed()
            composeRule
                .onNodeWithContentDescription("Open sessions for Configured Host")
                .performScrollTo()
                .assertIsDisplayed()

            discovery.failure = DiscoveryFailure.Network()
            composeRule.onNodeWithText("Discover").performClick()
            composeRule
                .onNodeWithText("Tailscale device discovery could not reach the network")
                .assertIsDisplayed()
            assertNoContentDescription("Discovering tailnet devices")

            composeRule.setActivityContent {
                MaterialTheme {
                    Surface {
                        HostsScreen(
                            state =
                                HostsUiState.Ready(
                                    hosts = emptyList(),
                                    suggestions = emptyList(),
                                    tokenConfigured = false,
                                ),
                            onRetry = {},
                            onSubmitHost = {
                                SaveResult.Failed(UiMessage.Literal("Host storage failed"))
                            },
                            onToggleFavorite = {},
                            onDeleteHost = {
                                SaveResult.Failed(UiMessage.Literal("Delete storage failed"))
                            },
                            onDiscover = {},
                            onSaveToken = {
                                SaveResult.Failed(UiMessage.Literal("Token storage failed"))
                            },
                            onClearToken = {
                                SaveResult.Failed(UiMessage.Literal("Token clear failed"))
                            },
                            onDismissNotice = {},
                            keyPicker = appHostKeyPicker(SshKeysUi(), null),
                        )
                    }
                }
            }
            composeRule.onNodeWithText("API token").performClick()
            composeRule
                .onNode(hasSetTextAction() and hasText("API token"))
                .performTextInput("retained-token")
            composeRule.onNodeWithText("Save").performClick()
            composeRule.onNodeWithText("Token storage failed").assertIsDisplayed()
            composeRule.onNode(hasSetTextAction() and hasText("retained-token")).assertIsDisplayed()
            composeRule.onNodeWithText("Cancel").performClick()

            val deleteHost =
                SavedHost(
                    id = "delete",
                    displayName = "Delete Me",
                    address = "delete.tail.ts.net",
                    user = "tntmux",
                )
            composeRule.setActivityContent {
                MaterialTheme {
                    Surface {
                        HostsScreen(
                            state =
                                HostsUiState.Ready(
                                    hosts = listOf(deleteHost),
                                    suggestions = emptyList(),
                                    tokenConfigured = false,
                                ),
                            onRetry = {},
                            onSubmitHost = {
                                SaveResult.Failed(UiMessage.Literal("Host storage failed"))
                            },
                            onToggleFavorite = {},
                            onDeleteHost = {
                                SaveResult.Failed(UiMessage.Literal("Delete storage failed"))
                            },
                            onDiscover = {},
                            onSaveToken = { SaveResult.Saved },
                            onClearToken = { SaveResult.Saved },
                            onDismissNotice = {},
                            keyPicker = appHostKeyPicker(SshKeysUi(), null),
                        )
                    }
                }
            }
            composeRule.onNodeWithContentDescription("More options for Delete Me").performClick()
            composeRule.onNodeWithText("Edit").performClick()
            assertSingleLabeledAction("Favorite")
            assertSingleLabeledAction("Tailscale SSH (none)")
            assertSingleLabeledAction("SSH key")
            composeRule
                .onNode(hasSetTextAction() and hasText("Delete Me"))
                .performTextReplacement("Delete draft retained")
            composeRule.onNodeWithText("Delete").performClick()
            composeRule.onNodeWithText("Delete host?").assertIsDisplayed()
            composeRule.onNodeWithText("Delete host").performClick()
            composeRule.onNodeWithText("Delete storage failed").assertIsDisplayed()
            composeRule
                .onNode(hasSetTextAction() and hasText("Delete draft retained"))
                .assertIsDisplayed()
        } finally {
            viewModelScope.cancel()
        }
        proveTheHostCycleAndTheOfflineCore()
        proveTheBarColorInTheHostStore()
        proveTheStopFoldsTheForegroundIntoTheEnergyLedger()
    }

    /**
     * A password host through the editor and the real view model: refused without its password,
     * saved, kept on a blank field, renamed, made a favorite and deleted, its stored password
     * following each step. Its copy command makes the app's device key, in the Keystore where the
     * phone holds Ed25519 keys, else encrypted with a Keystore key; one the case made goes again.
     * Then the native core in the app's process, with no SSH fixture: its host-pin store under the
     * app's storage, and a refused connection's failure kind.
     */
    private fun proveTheHostCycleAndTheOfflineCore() {
        val files = instrumentation.targetContext.filesDir.resolve("coverage-pilot")
        files.deleteRecursively()
        // The pin store writes into a folder it doesn't make.
        files.mkdirs()
        val passwords = RecordingPasswordRepository()
        // The process's own vault: a second DataStore on its file would be refused.
        val sshKeys = instrumentation.targetContext.appGraph.sshKeys
        val keyBefore = runBlocking { sshKeys.existingDeviceKey() }
        val core =
            TntmuxCore(
                CoreConfig(
                    knownHostsFiles = emptyList(),
                    hostPinsFile = files.resolve("host_pins").absolutePath,
                ),
            )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val viewModel =
                HostsViewModel(
                    InstrumentationHostRepository(),
                    InstrumentationTokenRepository(),
                    passwords,
                    InstrumentationDiscovery(),
                    sshKeys,
                    scope,
                )
            composeRule.setActivityContent {
                val state by viewModel.state.collectAsState()
                MaterialTheme {
                    Surface {
                        HostsScreen(
                            state = state,
                            onRetry = viewModel::retryLoad,
                            onSubmitHost = viewModel::submitHost,
                            onToggleFavorite = viewModel::toggleFavorite,
                            onDeleteHost = viewModel::deleteHost,
                            onDiscover = viewModel::discover,
                            onSaveToken = viewModel::saveToken,
                            onClearToken = viewModel::clearToken,
                            onDismissNotice = viewModel::dismissNotice,
                            onDeviceKeyInstallCommand = viewModel::deviceKeyInstallCommand,
                            onShowNotice = viewModel::showNotice,
                            keyPicker = appHostKeyPicker(SshKeysUi(), null),
                        )
                    }
                }
            }

            // A password host: the editor refuses it without its password, then the view model
            // saves it.
            // (Scrolled to first: a phone's keyboard can leave the dialog's lower fields out of
            // view.)
            waitForText("Add host").performClick()
            hostField("Name").performScrollTo().performTextInput(PILOT_HOST_NAME)
            hostField("Host or MagicDNS name")
                .performScrollTo()
                .performTextInput(PILOT_HOST_ADDRESS)
            hostField("SSH user").performScrollTo().performTextInput("tntmux")
            composeRule
                .onNode(hasText(PASSWORD_SIGN_IN) and hasClickAction())
                .performScrollTo()
                .performClick()
            composeRule.onNodeWithText("Save").performClick()
            waitForText("An SSH password is required")
            hostField("SSH password").performScrollTo().performTextInput("pilot-password")

            // The device key, made in the Keystore or encrypted with a Keystore key, becomes the
            // copied key-install
            // command, and the editor says which it is and where it's kept.
            composeRule.onNodeWithText("Copy key-install command").performScrollTo().performClick()
            waitForText("Key-install command copied — paste it into sh, bash or zsh on the host")
            val deviceKey = checkNotNull(runBlocking { sshKeys.existingDeviceKey() })
            val storageNote =
                when (deviceKey.storage) {
                    KeyStorage.KEYSTORE -> "Kept in this phone's secure hardware."
                    KeyStorage.ENCRYPTED ->
                        "This phone's secure hardware can't hold this key type, so it's encrypted with a hardware key instead."
                }
            waitForText("Device key ${deviceKey.fingerprint}\n$storageNote")
            val holding =
                if (deviceKey.storage == KeyStorage.KEYSTORE) KeyHolding.HELD else KeyHolding.SEALED
            assertEquals(
                SavedKey(deviceKey.publicKey, holding),
                AppCredentials(passwords, sshKeys).key(DEVICE_KEY_ID),
            )

            composeRule.onNodeWithText("Save").performClick()
            waitForText("Host added")
            composeRule
                .onNodeWithContentDescription("Open sessions for $PILOT_HOST_NAME")
                .assertIsDisplayed()
            assertEquals(listOf("pilot-password"), passwords.saved())
            // The command, made again through the view model (with a new file suffix): Android
            // denies clipboard
            // reads to a window without focus, which a cold emulator's system "not responding"
            // dialogs take.
            val command = runBlocking { viewModel.deviceKeyInstallCommand() }.orEmpty()
            assertTrue("command: $command", command.startsWith("umask 077;"))
            assertTrue("command: $command", command.contains("\n${deviceKey.publicKey}\n"))

            // Kept: the saved password stays when its field is left blank, and a rename saves as an
            // update.
            composeRule
                .onNodeWithContentDescription("More options for $PILOT_HOST_NAME")
                .performClick()
            composeRule.onNodeWithText("Edit").performClick()
            waitForText("Leave blank to keep the saved password")
            hostField(PILOT_HOST_NAME)
                .performScrollTo()
                .performTextReplacement("$PILOT_HOST_NAME 2")
            composeRule.onNodeWithText("Save").performClick()
            waitForText("Host updated")
            assertEquals(listOf("pilot-password"), passwords.saved())
            composeRule
                .onNodeWithContentDescription("More options for $PILOT_HOST_NAME 2")
                .performClick()
            composeRule.onNodeWithText("Favorite").performClick()
            waitForText("★ $PILOT_HOST_NAME 2")

            composeRule
                .onNodeWithContentDescription("More options for $PILOT_HOST_NAME 2")
                .performClick()
            composeRule.onNodeWithText("Edit").performClick()
            composeRule.onNodeWithText("Delete").performClick()
            composeRule.onNodeWithText("Delete host").performClick()
            waitForText("Host removed")
            assertEquals(emptyList<String>(), passwords.saved())
            assertNoContentDescription("Open sessions for $PILOT_HOST_NAME 2")

            // The host-pin store: a pin the core accepts shows in the host's key settings and goes
            // from there.
            val terminals = FfiTerminalService(core, MutableStateFlow(emptyMap()))
            val key = deviceKey.publicKey.split(' ').take(2).joinToString(" ")
            val blob = Base64.decode(key.substringAfter(' '), Base64.DEFAULT)
            val fingerprint =
                "SHA256:" +
                    Base64.encodeToString(
                        MessageDigest.getInstance("SHA-256").digest(blob),
                        Base64.NO_PADDING or Base64.NO_WRAP,
                    )
            val pinned =
                SavedHost(
                    id = "pilot-pins",
                    displayName = PILOT_HOST_NAME,
                    address = PILOT_HOST_ADDRESS,
                    user = "tntmux",
                )
            val contact =
                HostKeyFirstContact(
                    PILOT_HOST_ADDRESS,
                    22u,
                    "ssh-ed25519",
                    fingerprint,
                    key,
                    emptyList(),
                )
            assertTrue(runBlocking { terminals.acceptHostKey(contact) })
            composeRule.setActivityContent {
                MaterialTheme {
                    Surface { HostPinsScreen(host = pinned, service = terminals, onBack = {}) }
                }
            }
            waitForText(fingerprint)
            composeRule.onNodeWithText("Remove pin…").performClick()
            waitForText("Remove pin").performClick()
            waitForText("No host keys are pinned for this host.")
            assertTrue(runBlocking { terminals.listHostPins(pinned) }.isEmpty())

            // A refused connection, from both services, fails as a connection failure.
            val refused =
                SavedHost(
                    id = "pilot-refused",
                    displayName = "Refused",
                    address = "127.0.0.1",
                    port = 1,
                    user = "tntmux",
                )
            val sessions = FfiSessionService({ core })
            val listing = runCatching {
                runBlocking { sessions.listSessions(refused) }
            }
                .exceptionOrNull()
            assertEquals(SessionFailureKind.CONNECTION, (listing as? SessionListFailure)?.kind)
            val check = runCatching {
                runBlocking { terminals.checkHost(refused) }
            }
                .exceptionOrNull()
            assertTrue(
                "checkHost: $check",
                check is TntmuxException.Connect || check is TntmuxException.RetryableTransport,
            )
        } finally {
            scope.cancel()
            core.shutdown()
            core.close()
            files.deleteRecursively()
            if (keyBefore == null)
                runBlocking {
                    sshKeys.existingDeviceKey()?.let { sshKeys.forget(DEVICE_KEY_ID, it) }
                }
        }
    }

    /**
     * First, MainActivity's own start settles before the case replaces its desktop: the collection
     * is loaded and the desktop has drawn, with activity marked as a touch marks it while the case
     * waits, so a slow first frame still counts as an active one. Before, the pilot's counts
     * followed how fast the emulator started. It reads the process's state, so in a run of the
     * whole class it returns at once after the first case.
     */
    private fun settleTheAppsStart() {
        val services = instrumentation.targetContext.appGraph
        var collection = services.collection.state.value
        var frames = 0L
        val settled =
            pollUntil(20_000, 50) {
                services.energy.userActivity()
                collection = services.collection.state.value
                frames = services.energy.frames.frames.get()
                collection.saved != null && !collection.loading && frames > 0
            }
        if (!settled) {
            fail(
                "the app's start never settled: loading ${collection.loading}, saved ${collection.saved != null}, $frames frames",
            )
        }
    }

    /**
     * Last, the activity stops as Home stops it, and the energy ledger in the app's storage gains
     * the foreground span it ran, read from the device's own /proc: the stop's save and its saved
     * state run before the case ends, in every pilot run, not only when the runner's teardown
     * happens to finish first. The span must grow past the ledger saved before the stop, which an
     * earlier case in the same process may have saved. A save is decoded once it replaced the file;
     * one from before the stop is stamped earlier, so the loop goes on past it.
     */
    private fun proveTheStopFoldsTheForegroundIntoTheEnergyLedger() {
        val file = instrumentation.targetContext.filesDir.resolve("diagnostics/energy.json")
        val stopped = System.currentTimeMillis()
        var seen = file.takeIf { it.exists() }?.readBytes()
        val before = seen?.let { EnergyStore(file).load() }?.foreground ?: ForegroundCpu()
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        var saved: EnergyLedger? = null
        val folded =
            pollUntil(10_000, 20) {
                val bytes = file.takeIf { it.exists() }?.readBytes()
                if (bytes != null && (seen == null || !bytes.contentEquals(seen))) {
                    seen = bytes
                    saved = EnergyStore(file).load()
                }
                val ledger = saved
                ledger != null && ledger.savedUnixMs >= stopped && ledger.foreground.ms > before.ms
            }
        if (!folded) fail("the stop saved no foreground span: $saved")
        val foreground = checkNotNull(saved).foreground
        if (foreground.cpuMs <= before.cpuMs)
            fail("the foreground span cost no CPU: $before, then $foreground")
        if (foreground.cpu.isEmpty()) fail("the foreground span named no threads: $foreground")
    }

    /**
     * A connection's title bar color through the app's DataStore host store on the device: saved in
     * capitals, as the catalog file holds it; refused, leaving the file as it was, when it isn't a
     * color; and cleared to the theme's.
     */
    private fun proveTheBarColorInTheHostStore() {
        val file = instrumentation.targetContext.filesDir.resolve(BAR_COLOR_STORE)
        file.delete()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store =
                DataStoreHostRepository(
                    DataStoreFactory.create(
                        serializer = HostCatalogSerializer,
                        scope = scope,
                        produceFile = { file },
                    ),
                )
            val host =
                SavedHost(
                    id = "pilot-bar",
                    displayName = PILOT_HOST_NAME,
                    address = PILOT_HOST_ADDRESS,
                    user = "tntmux",
                )
            fun stored() = HostCatalogCodec.decode(file.readBytes()).hosts.single().barColor
            runBlocking {
                store.upsert(host)
                store.setBarColor(host.id, "5d86cf")
            }
            assertEquals("#5D86CF", runBlocking { store.snapshot() }.hosts.single().barColor)
            assertEquals("#5D86CF", stored())
            // The file itself holds capitals; decoding would normalize a lowercase color.
            if (!file.readText().contains("\"#5D86CF\""))
                fail("the catalog file holds ${file.readText()}")

            val refused = runCatching {
                runBlocking { store.setBarColor(host.id, "blue") }
            }
                .exceptionOrNull()
            assertEquals(BAR_COLOR_PROBLEM, (refused as? IllegalArgumentException)?.message)
            assertEquals("#5D86CF", stored())

            runBlocking { store.setBarColor(host.id, null) }
            assertNull(stored())
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    private fun hostField(label: String) = composeRule.onNode(hasSetTextAction() and hasText(label))

    private fun waitForText(text: String): SemanticsNodeInteraction {
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
        }
        return composeRule.onNodeWithText(text)
    }

    @Test
    fun testSuggestionPersistenceBeforeProcessDeath() {
        val targetContext = instrumentation.targetContext
        val storeFile = targetContext.filesDir.resolve(SUGGESTION_STORE)
        storeFile.delete()
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val viewModelScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val repository =
            DataStoreHostRepository(
                DataStoreFactory.create(
                    serializer = HostCatalogSerializer,
                    scope = storeScope,
                    produceFile = { storeFile },
                ),
            )
        val discovery =
            InstrumentationDiscovery().apply {
                result =
                    listOf(
                        DeviceSuggestion(
                            id = TRANSIENT_SUGGESTION_ADDRESS,
                            displayName = TRANSIENT_SUGGESTION_NAME,
                            address = TRANSIENT_SUGGESTION_ADDRESS,
                            os = "linux",
                            tags = emptyList(),
                        ),
                        DeviceSuggestion(
                            id = ACCEPTED_SUGGESTION_ADDRESS,
                            displayName = ACCEPTED_SUGGESTION_NAME,
                            address = ACCEPTED_SUGGESTION_ADDRESS,
                            os = "linux",
                            tags = emptyList(),
                        ),
                    )
            }
        val viewModel =
            HostsViewModel(
                repository,
                InstrumentationTokenRepository("instrumentation-token"),
                InstrumentationPasswordRepository,
                discovery,
                NoDeviceKeys,
                viewModelScope,
            )
        try {
            composeRule.setActivityContent {
                val state by viewModel.state.collectAsState()
                MaterialTheme {
                    Surface {
                        HostsScreen(
                            state = state,
                            onRetry = viewModel::retryLoad,
                            onSubmitHost = viewModel::submitHost,
                            onToggleFavorite = viewModel::toggleFavorite,
                            onDeleteHost = viewModel::deleteHost,
                            onDiscover = viewModel::discover,
                            onSaveToken = viewModel::saveToken,
                            onClearToken = viewModel::clearToken,
                            onDismissNotice = viewModel::dismissNotice,
                            keyPicker = appHostKeyPicker(SshKeysUi(), null),
                        )
                    }
                }
            }

            composeRule.onNodeWithText("Discover").performClick()
            val transientDescription =
                "Suggested host $TRANSIENT_SUGGESTION_NAME at $TRANSIENT_SUGGESTION_ADDRESS"
            val acceptedDescription =
                "Suggested host $ACCEPTED_SUGGESTION_NAME at $ACCEPTED_SUGGESTION_ADDRESS"
            composeRule
                .onNodeWithContentDescription(transientDescription)
                .performScrollTo()
                .assertIsDisplayed()
            composeRule
                .onNodeWithContentDescription(acceptedDescription)
                .performScrollTo()
                .assertIsDisplayed()
            composeRule
                .onNode(
                    hasText("Add") and hasAnyAncestor(hasContentDescription(acceptedDescription)),
                )
                .performClick()
            composeRule
                .onNode(hasSetTextAction() and hasText("SSH user"))
                .performTextInput("tntmux")
            composeRule.onNodeWithText("Save").performClick()
            val acceptedHostDescription = "Open sessions for $ACCEPTED_SUGGESTION_NAME"
            composeRule.waitUntil(5_000) {
                composeRule
                    .onAllNodes(hasContentDescription(acceptedHostDescription))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            composeRule
                .onNodeWithContentDescription(acceptedHostDescription)
                .performScrollTo()
                .assertIsDisplayed()
            composeRule
                .onNodeWithContentDescription(transientDescription)
                .performScrollTo()
                .assertIsDisplayed()

            val persisted = runBlocking { repository.snapshot() }
            assertEquals(listOf(ACCEPTED_SUGGESTION_ADDRESS), persisted.hosts.map { it.address })
        } finally {
            viewModelScope.cancel()
            storeScope.cancel()
        }
    }

    @Test
    fun testSuggestionPersistenceAfterProcessDeath() {
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val viewModelScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val repository =
            DataStoreHostRepository(
                DataStoreFactory.create(
                    serializer = HostCatalogSerializer,
                    scope = storeScope,
                    produceFile = {
                        instrumentation.targetContext.filesDir.resolve(SUGGESTION_STORE)
                    },
                ),
            )
        val viewModel =
            HostsViewModel(
                repository,
                InstrumentationTokenRepository("instrumentation-token"),
                InstrumentationPasswordRepository,
                InstrumentationDiscovery(),
                NoDeviceKeys,
                viewModelScope,
            )
        try {
            composeRule.setActivityContent {
                val state by viewModel.state.collectAsState()
                MaterialTheme {
                    Surface {
                        HostsScreen(
                            state = state,
                            onRetry = viewModel::retryLoad,
                            onSubmitHost = viewModel::submitHost,
                            onToggleFavorite = viewModel::toggleFavorite,
                            onDeleteHost = viewModel::deleteHost,
                            onDiscover = viewModel::discover,
                            onSaveToken = viewModel::saveToken,
                            onClearToken = viewModel::clearToken,
                            onDismissNotice = viewModel::dismissNotice,
                            keyPicker = appHostKeyPicker(SshKeysUi(), null),
                        )
                    }
                }
            }
            val acceptedHostDescription = "Open sessions for $ACCEPTED_SUGGESTION_NAME"
            composeRule.waitUntil(5_000) {
                composeRule
                    .onAllNodes(hasContentDescription(acceptedHostDescription))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            composeRule
                .onNodeWithContentDescription(acceptedHostDescription)
                .performScrollTo()
                .assertIsDisplayed()
            assertNoContentDescription(
                "Suggested host $TRANSIENT_SUGGESTION_NAME at $TRANSIENT_SUGGESTION_ADDRESS",
            )
            val persisted = runBlocking { repository.catalog.first() }
            assertEquals(listOf(ACCEPTED_SUGGESTION_ADDRESS), persisted.hosts.map { it.address })
        } finally {
            viewModelScope.cancel()
            storeScope.cancel()
        }
    }

    @Test
    fun testSavedHostMapsToCoreAndConnectsWithExplicitUser() {
        val arguments = InstrumentationRegistry.getArguments()
        val port = requireNotNull(arguments.getString("harnessPort")).toInt()
        val knownHosts = requireNotNull(arguments.getString("harnessKnownHosts"))
        // The harness key imported into the app: an SSH-key host saved with it signs in through the
        // app's vault, and
        // once it's deleted, that host's sign-in says its key is lost.
        val sshKeys = InstrumentationRegistry.getInstrumentation().targetContext.appGraph.sshKeys
        val keyId = importHarnessKey(requireNotNull(arguments.getString("harnessIdentity")))
        try {
            val saved =
                SavedHost(
                    id = "android-harness",
                    displayName = "Android harness",
                    // The emulator's host loopback, or a device's adb reverse
                    // (run-device-tests.sh).
                    address = arguments.getString("harnessAddress") ?: "10.0.2.2",
                    port = port,
                    user = "tntmux",
                    authFlavor = AuthFlavor.SSH_KEY,
                    keyId = keyId,
                )
            val keyHost =
                HostCatalogCodec.decode(HostCatalogCodec.encode(HostCatalog(hosts = listOf(saved))))
                    .hosts
                    .single()
            assertEquals("tntmux", keyHost.toCoreHostConfig().user)
            fun signIn(command: List<String>): com.tntmux.ffi.ExecResult {
                val keyCore =
                    TntmuxCore(
                        CoreConfig(
                            knownHostsFiles = listOf(knownHosts),
                            hostPinsFile = null,
                        ),
                    )
                try {
                    keyCore.setCredentialSource(
                        AppCredentials(InstrumentationPasswordRepository, sshKeys),
                    )
                    return keyCore.exec(keyHost.toCoreHostConfig(), command)
                } finally {
                    keyCore.shutdown()
                    keyCore.close()
                }
            }
            val output = signIn(listOf("printf", "android-key-ok"))
            assertEquals(0, output.exitCode)
            assertEquals("android-key-ok", output.stdout.toString(Charsets.UTF_8))
            runBlocking { sshKeys.delete(keyId) }
            val lost =
                assertThrows(TntmuxException.CredentialUnavailable::class.java) {
                    signIn(listOf("true"))
                }
            assertTrue(lost.lost)
        } finally {
            runBlocking { sshKeys.delete(keyId) }
        }
    }

    /**
     * Opens the Connections host list from the workspace drawer, which DesktopTestAccess.kt opens
     * on the desktop.
     */
    private fun openHostCollection() {
        composeRule.openWorkspaceMenu()
        composeRule
            .onNode(hasText("Connections") and hasClickAction())
            .performScrollTo()
            .performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasText("Add host")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun assertVisibleText(
        text: String,
        favorite: Boolean,
    ) {
        val label = if (favorite) "★ $text" else text
        val description = "Open sessions for $text"
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodes(hasContentDescription(description) and hasText(label))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule
            .onNode(hasContentDescription(description) and hasText(label))
            .performScrollTo()
            .assertIsDisplayed()
    }

    private fun assertNoContentDescription(description: String) {
        composeRule.waitForIdle()
        assertTrue(
            "unexpected accessibility node: $description",
            composeRule
                .onAllNodes(hasContentDescription(description))
                .fetchSemanticsNodes()
                .isEmpty(),
        )
    }

    private fun assertSingleLabeledAction(label: String) {
        composeRule.waitForIdle()
        val labeledControls =
            composeRule
                .onAllNodes(hasText(label) and hasClickAction())
                .fetchSemanticsNodes()
                .filter { node ->
                    node.config.contains(SemanticsProperties.ToggleableState) ||
                        node.config.contains(SemanticsProperties.Selected)
                }
        assertEquals(
            "$label should expose one merged click action",
            1,
            labeledControls.size,
        )
    }
}

private class InstrumentationHostRepository(initial: HostCatalog = HostCatalog()) : HostRepository {
    private val mutableCatalog = MutableStateFlow(initial)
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
                    mutableCatalog.value.hosts.map {
                        if (it.id == id) it.copy(favorite = favorite) else it
                    },
            )
    }
}

private object InstrumentationPasswordRepository : PasswordRepository {
    override suspend fun readPassword(hostId: String): String? = null

    override suspend fun savePassword(
        hostId: String,
        password: String,
    ) = Unit

    override suspend fun clearPassword(hostId: String) = Unit
}

/** The device key is the host editor's own concern; these cases never make one. */
private object NoDeviceKeys : DeviceKeys {
    override suspend fun publicDeviceKey() = DeviceKeyAvailability.Unavailable

    override val savedDeviceKey: kotlinx.coroutines.flow.Flow<DeviceKeyInfo?> =
        kotlinx.coroutines.flow.flowOf(null)
}

/**
 * The passwords a view model stored, by host: the coverage pilot's check that a blank field keeps
 * one.
 */
private class RecordingPasswordRepository : PasswordRepository {
    private val passwords = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun saved(): List<String> = passwords.values.toList()

    override suspend fun readPassword(hostId: String): String? = passwords[hostId]

    override suspend fun savePassword(
        hostId: String,
        password: String,
    ) {
        passwords[hostId] = password
    }

    override suspend fun clearPassword(hostId: String) {
        passwords.remove(hostId)
    }
}

private class InstrumentationTokenRepository(initial: String? = null) : TokenRepository {
    private val mutableConfigured = MutableStateFlow(initial != null)
    private var token: String? = initial
    override val configured: Flow<Boolean> = mutableConfigured

    override suspend fun readToken(): String? = token

    override suspend fun saveToken(token: String) {
        this.token = token
        mutableConfigured.value = true
    }

    override suspend fun clearToken() {
        token = null
        mutableConfigured.value = false
    }
}

private class InstrumentationDiscovery : DiscoveryService {
    var result: List<DeviceSuggestion> = emptyList()
    var failure: DiscoveryFailure? = null

    override suspend fun discover(token: String): List<DeviceSuggestion> {
        failure?.let { throw it }
        return result
    }
}
