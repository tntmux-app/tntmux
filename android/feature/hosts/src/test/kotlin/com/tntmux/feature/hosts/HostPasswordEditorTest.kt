package com.tntmux.feature.hosts

import androidx.compose.runtime.saveable.SaverScope
import com.tntmux.core.data.HostRepository
import com.tntmux.core.discovery.DeviceSuggestion
import com.tntmux.core.discovery.DiscoveryService
import com.tntmux.core.keyvault.DeviceKeyAvailability
import com.tntmux.core.keyvault.DeviceKeyInfo
import com.tntmux.core.keyvault.DeviceKeys
import com.tntmux.core.keyvault.KeyStorage
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.HostDraft
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.sortedHosts
import com.tntmux.core.secrets.PasswordRepository
import com.tntmux.core.secrets.TokenRepository
import com.tntmux.core.ui.UiMessage
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Test

class HostPasswordEditorTest {
    /**
     * The test's cancellation, or a copy of it that stack-trace recovery made crossing a
     * suspension.
     */
    private fun Throwable?.isRotation(): Boolean =
        this is CancellationException && message == "rotated"

    private fun SavedHost.toDraftEdit(
        password: String,
        flavor: AuthFlavor = authFlavor,
    ): HostDraft =
        HostDraft(
            id = id,
            displayName = displayName,
            address = address,
            port = port.toString(),
            user = user.orEmpty(),
            authFlavor = flavor,
            password = password,
            passwordSaved = passwordSaved,
        )

    private fun passwordDraft(
        password: String,
        passwordSaved: Boolean = false,
        address: String = "devbox",
    ): HostDraft =
        HostDraft(
            displayName = "Agent VM",
            address = address,
            user = "tntmux",
            authFlavor = AuthFlavor.PASSWORD,
            password = password,
            passwordSaved = passwordSaved,
        )

    private suspend fun awaitReady(viewModel: HostsViewModel) =
        withTimeout(1_000) { viewModel.state.first { it is HostsUiState.Ready } }

    private fun assertTrue(
        condition: Boolean,
        message: String,
    ) {
        if (!condition) throw AssertionError(message)
    }

    private fun assertFalse(
        condition: Boolean,
        message: String,
    ) = assertTrue(!condition, message)

    private fun assertEquals(
        expected: Any?,
        actual: Any?,
        message: String,
    ) {
        if (expected != actual) {
            throw AssertionError("$message: expected <$expected>, got <$actual>")
        }
    }

    @Test
    fun theEditorsSavedDraftNeverHoldsItsPassword() {
        val draft =
            passwordDraft(password = "hunter2", passwordSaved = true)
                .copy(
                    id = "host",
                    displayName = "Work",
                    port = "2222",
                    user = "alice",
                    favorite = true,
                )
        val scope = SaverScope { true }
        val saved = with(HostDraftSaver) { scope.save(draft) }
        assertFalse(saved.toString().contains("hunter2"), "the saved draft holds its password")
        assertEquals(draft.copy(password = ""), HostDraftSaver.restore(saved!!), "round trip")
        // A closed editor saves as an empty list (null saves nothing) and restores closed; garbage
        // restores nothing.
        val closed = with(HostDraftSaver) { scope.save(null) }
        assertEquals(emptyList<Any?>(), closed, "closed")
        assertEquals(null, HostDraftSaver.restore(closed!!), "restored closed")
        assertEquals(null, HostDraftSaver.restore("not a draft"), "garbage")
        val fields = saved as List<*>
        val unsupportedSignIn = ArrayList(fields).apply { this[5] = "IDENTITY_FILE" }
        val oldDraft = ArrayList(fields).apply { add(6, "/keys/k") }
        val oldDraftMatchingSize = ArrayList(oldDraft).apply { removeAt(10) }
        assertEquals(null, HostDraftSaver.restore(unsupportedSignIn), "an unknown sign-in")
        assertEquals(null, HostDraftSaver.restore(oldDraft), "an earlier draft")
        assertEquals(
            null,
            HostDraftSaver.restore(oldDraftMatchingSize),
            "an older draft of the same size",
        )
        assertEquals(null, HostFormStateSaver.restore(arrayListOf<Any?>()), "no form")
        val form = HostFormStateSaver.restore(saved)
        assertEquals(draft.copy(password = ""), form?.draft, "the form's draft")
        val fresh = newHostForm(draft)()
        assertEquals(draft, fresh.draft, "a fresh form's draft")
        assertEquals(
            saved,
            with(HostFormStateSaver) { scope.save(fresh) },
            "the form saves as its draft",
        )
    }

    @Test
    fun theEditorsSavedDraftKeepsItsTitleBarColor() {
        val draft =
            passwordDraft(password = "")
                .copy(
                    id = "host",
                    displayName = "Work",
                    user = "alice",
                    barColor = "#1E9E8A",
                )
        val saved = with(HostDraftSaver) { SaverScope { true }.save(draft) }
        assertEquals(draft.copy(password = ""), HostDraftSaver.restore(saved!!), "round trip")
        // An older build's nine fields restore closed, not as a different draft.
        assertEquals(
            null,
            HostDraftSaver.restore((saved as List<*>).dropLast(1)),
            "an older bundle",
        )
    }

    @Test
    fun viewModelPersistsAndClearsPasswords(): Unit = runBlocking {
        val hosts = MapHostRepository()
        val passwords = MapPasswordRepository()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val viewModel =
                HostsViewModel(
                    hosts,
                    MapTokenRepository(),
                    passwords,
                    EmptyDiscovery,
                    FixedDeviceKeys(),
                    scope,
                )
            awaitReady(viewModel)

            assertEquals(
                SaveResult.Saved,
                viewModel.submitHost(passwordDraft(password = "pw-one")),
                "password add",
            )
            val added = hosts.snapshot().hosts.single()
            assertEquals("pw-one", passwords.readPassword(added.id), "password stored by host id")
            assertEquals(true, added.passwordSaved, "password marker persisted")

            val edited = added.toDraftEdit(password = "")
            assertEquals(
                SaveResult.Saved,
                viewModel.submitHost(edited),
                "blank edit keeps saved password",
            )
            assertEquals(
                "pw-one",
                passwords.readPassword(added.id),
                "blank edit cleared the password",
            )

            for (secret in listOf(" exact ", " ", "\u2003")) {
                assertEquals(
                    SaveResult.Saved,
                    viewModel.submitHost(added.toDraftEdit(password = secret)),
                    "exact replacement",
                )
                assertEquals(secret, passwords.readPassword(added.id), "replacement was changed")
            }

            val switched = added.toDraftEdit(password = "", flavor = AuthFlavor.TAILSCALE_SSH)
            assertEquals(SaveResult.Saved, viewModel.submitHost(switched), "flavor switch")
            assertEquals(
                null,
                passwords.readPassword(added.id),
                "switching away must clear the password",
            )
            assertEquals(
                false,
                hosts.snapshot().hosts.single().passwordSaved,
                "stale password marker",
            )

            assertEquals(
                SaveResult.Saved,
                viewModel.submitHost(passwordDraft(password = "pw-two", address = "otherhost")),
                "second host",
            )
            val second = hosts.snapshot().hosts.single { it.address == "otherhost" }
            assertEquals(SaveResult.Saved, viewModel.deleteHost(second), "delete")
            assertEquals(null, passwords.readPassword(second.id), "delete must clear the password")
        } finally {
            scope.cancel()
        }

        val failingScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val failingHosts = MapHostRepository()
            val failingPasswords = FailingPasswordRepository()
            val viewModel =
                HostsViewModel(
                    failingHosts,
                    MapTokenRepository(),
                    failingPasswords,
                    EmptyDiscovery,
                    FixedDeviceKeys(),
                    failingScope,
                )
            awaitReady(viewModel)
            assertEquals(
                SaveResult.Failed(UiMessage.Resource(R.string.hosts_password_save_failed)),
                viewModel.submitHost(passwordDraft(password = "pw")),
                "cipher failure must surface on the dialog",
            )
            assertEquals(
                0,
                failingHosts.snapshot().hosts.size,
                "host stranded without its password",
            )
        } finally {
            failingScope.cancel()
        }
    }

    @Test
    fun deviceKeyInstallCommandFromViewModel(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val viewModel =
                HostsViewModel(
                    MapHostRepository(),
                    MapTokenRepository(),
                    MapPasswordRepository(),
                    EmptyDiscovery,
                    FixedDeviceKeys(),
                    scope,
                )
            awaitReady(viewModel)
            assertEquals(
                null,
                (viewModel.state.value as HostsUiState.Ready).deviceKey,
                "no key made yet",
            )
            val command = viewModel.deviceKeyInstallCommand()
            assertTrue(
                command?.contains("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITest tntmux-android") ==
                    true,
                "view model must build the install command",
            )
            assertTrue(command?.contains("tntmux-device-") == true, "unique temp file missing")
            val noted =
                withTimeout(1_000) {
                    viewModel.state.first { (it as HostsUiState.Ready).deviceKey != null }
                }
            assertEquals(
                DeviceKeyInfo("SHA256:test", KeyStorage.KEYSTORE),
                (noted as HostsUiState.Ready).deviceKey,
                "the editor receives the key made for the command",
            )

            val broken =
                HostsViewModel(
                    MapHostRepository(),
                    MapTokenRepository(),
                    MapPasswordRepository(),
                    EmptyDiscovery,
                    FixedDeviceKeys(failure = IllegalStateException("no key")),
                    scope,
                )
            awaitReady(broken)
            assertEquals(
                null,
                broken.deviceKeyInstallCommand(),
                "a key that can't be made must map to null",
            )
            assertEquals(
                null,
                (broken.state.value as HostsUiState.Ready).deviceKey,
                "nor shows a note, unreadable",
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aFailedHostChangeLeavesThePasswordStoreAsItWas(): Unit = runBlocking {
        val hosts = MapHostRepository()
        val passwords = MapPasswordRepository()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val viewModel =
                HostsViewModel(
                    hosts,
                    MapTokenRepository(),
                    passwords,
                    EmptyDiscovery,
                    FixedDeviceKeys(),
                    scope,
                )
            awaitReady(viewModel)
            val hostDown = IllegalStateException("datastore unavailable")
            val couldNotSave = SaveResult.Failed(UiMessage.Resource(R.string.hosts_save_failed))

            // A new host that fails to save takes its password with it: nothing could ever clear it
            // later.
            hosts.writeFailure = hostDown
            assertEquals(
                couldNotSave,
                viewModel.submitHost(passwordDraft(password = "pw-new")),
                "new host",
            )
            assertEquals(0, hosts.snapshot().hosts.size, "no host was saved")
            assertEquals(
                emptySet<String>(),
                passwords.storedIds(),
                "the failed add left its password behind",
            )
            hosts.writeFailure = null
            assertEquals(
                SaveResult.Saved,
                viewModel.submitHost(passwordDraft(password = "pw-old")),
                "host add",
            )
            val host = hosts.snapshot().hosts.single()
            assertEquals(setOf(host.id), passwords.storedIds(), "one password, the host's")

            // An edit that fails to save puts back the previous password it replaced or cleared.
            hosts.writeFailure = hostDown
            assertEquals(
                couldNotSave,
                viewModel.submitHost(host.toDraftEdit(password = "pw-new")),
                "replace",
            )
            assertEquals(
                "pw-old",
                passwords.readPassword(host.id),
                "the failed edit kept its new password",
            )
            val switched = host.toDraftEdit(password = "", flavor = AuthFlavor.TAILSCALE_SSH)
            assertEquals(couldNotSave, viewModel.submitHost(switched), "flavor switch")
            assertEquals(
                "pw-old",
                passwords.readPassword(host.id),
                "the failed switch lost the password",
            )

            // The repository's own message still reaches the dialog.
            hosts.writeFailure = IllegalArgumentException("Duplicate host")
            assertEquals(
                SaveResult.Failed(UiMessage.Literal("Duplicate host")),
                viewModel.submitHost(host.toDraftEdit(password = "pw-new")),
                "validation message",
            )
            assertEquals(
                "pw-old",
                passwords.readPassword(host.id),
                "the refused edit kept its new password",
            )

            // An unreadable previous password can't be put back, so a failed edit leaves the new
            // one rather than
            // clearing a password that may only have been unreadable for a moment.
            hosts.writeFailure = hostDown
            passwords.readFailure = IOException("store unavailable")
            assertEquals(
                couldNotSave,
                viewModel.submitHost(host.toDraftEdit(password = "pw-new")),
                "unreadable",
            )
            passwords.readFailure = null
            assertEquals(
                "pw-new",
                passwords.readPassword(host.id),
                "the failed edit cleared the password",
            )
            hosts.writeFailure = null
            assertEquals(
                SaveResult.Saved,
                viewModel.submitHost(host.toDraftEdit(password = "pw-old")),
                "re-save",
            )

            // A put-back that fails too still reports the host's failure.
            hosts.writeFailure = hostDown
            passwords.writesBeforeFailure = 1
            assertEquals(
                couldNotSave,
                viewModel.submitHost(host.toDraftEdit(password = "pw-new")),
                "put-back fails",
            )
            passwords.writesBeforeFailure = Int.MAX_VALUE
            assertEquals("pw-new", passwords.readPassword(host.id), "the failed put-back wrote")
            hosts.writeFailure = null
            assertEquals(
                SaveResult.Saved,
                viewModel.submitHost(host.toDraftEdit(password = "pw-old")),
                "re-save 2",
            )

            // An edit that keeps the saved password changes nothing in the store, so a failure has
            // nothing to put
            // back: putting back "none" would clear the kept password.
            hosts.writeFailure = hostDown
            assertEquals(
                couldNotSave,
                viewModel.submitHost(host.toDraftEdit(password = "")),
                "keep",
            )
            assertEquals(
                "pw-old",
                passwords.readPassword(host.id),
                "the failed edit touched the kept password",
            )
            hosts.writeFailure = null

            // Cancelled midway, as a rotation cancels the dialog's scope, a change still puts the
            // password back
            // before the cancellation goes on.
            val rotated = kotlinx.coroutines.CancellationException("rotated")
            hosts.writeFailure = rotated
            val saveThrew = runCatching {
                viewModel.submitHost(host.toDraftEdit(password = "pw-new"))
            }
            assertTrue(
                saveThrew.exceptionOrNull().isRotation(),
                "cancellation swallowed: $saveThrew",
            )
            assertEquals(
                "pw-old",
                passwords.readPassword(host.id),
                "the cancelled edit kept its new password",
            )
            val deleteThrew = runCatching { viewModel.deleteHost(host) }
            assertTrue(
                deleteThrew.exceptionOrNull().isRotation(),
                "cancellation swallowed: $deleteThrew",
            )
            assertEquals(
                "pw-old",
                passwords.readPassword(host.id),
                "the cancelled delete lost the password",
            )
            hosts.writeFailure = null

            // A delete clears the password first, and puts it back if the host then stays.
            val couldNotRemove = SaveResult.Failed(UiMessage.Resource(R.string.hosts_remove_failed))
            hosts.writeFailure = hostDown
            assertEquals(couldNotRemove, viewModel.deleteHost(host), "delete fails")
            assertEquals(1, hosts.snapshot().hosts.size, "host removed")
            assertEquals(
                "pw-old",
                passwords.readPassword(host.id),
                "the failed delete lost the password",
            )
            hosts.writeFailure = null
            passwords.writesBeforeFailure = 0
            assertEquals(couldNotRemove, viewModel.deleteHost(host), "clear fails")
            assertEquals(1, hosts.snapshot().hosts.size, "host removed though its password stayed")
            passwords.writesBeforeFailure = Int.MAX_VALUE
            assertEquals("pw-old", passwords.readPassword(host.id), "password lost")

            // An unreadable password can't be put back after a failed delete: the host stays,
            // without it.
            hosts.writeFailure = hostDown
            passwords.readFailure = IOException("store unavailable")
            assertEquals(couldNotRemove, viewModel.deleteHost(host), "unreadable delete")
            passwords.readFailure = null
            hosts.writeFailure = null
            assertEquals(1, hosts.snapshot().hosts.size, "host removed")
            assertEquals(null, passwords.readPassword(host.id), "an unreadable password came back")
            assertEquals(SaveResult.Saved, viewModel.deleteHost(host), "delete")
            assertEquals(0, passwords.storedIds().size, "the delete stranded the password")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aCancelledHostChangeStillFinishes(): Unit = runBlocking {
        val hosts = MapHostRepository()
        val passwords = MapPasswordRepository()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val viewModel =
                HostsViewModel(
                    hosts,
                    MapTokenRepository(),
                    passwords,
                    EmptyDiscovery,
                    FixedDeviceKeys(),
                    scope,
                )
            awaitReady(viewModel)

            // A rotation cancels the dialog's scope while the host write waits. The add still lands
            // whole: the
            // host and its password, not a put-back that leaves neither.
            val addGate = CompletableDeferred<Unit>()
            hosts.writeGate = addGate
            val add = scope.async { viewModel.submitHost(passwordDraft(password = "pw")) }
            assertFalse(add.isCompleted, "the add didn't wait on the host write")
            add.cancel()
            addGate.complete(Unit)
            add.join()
            val host =
                checkNotNull(hosts.snapshot().hosts.singleOrNull()) {
                    "the cancelled add lost its host"
                }
            assertEquals(
                "pw",
                passwords.readPassword(host.id),
                "the cancelled add lost its password",
            )

            // The same for a delete: the host goes with its password, rather than staying behind
            // with it.
            val deleteGate = CompletableDeferred<Unit>()
            hosts.writeGate = deleteGate
            val delete = scope.async { viewModel.deleteHost(host) }
            assertFalse(delete.isCompleted, "the delete didn't wait on the host write")
            delete.cancel()
            deleteGate.complete(Unit)
            delete.join()
            assertEquals(0, hosts.snapshot().hosts.size, "the cancelled delete kept its host")
            assertEquals(
                emptySet<String>(),
                passwords.storedIds(),
                "the cancelled delete kept its password",
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aMalformedDeviceKeyMakesNoInstallCommandInsteadOfCrashing(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val keys = FixedDeviceKeys(publicKey = "ssh-ed25519 AAAA\nrm -rf ~")
            val viewModel =
                HostsViewModel(
                    MapHostRepository(),
                    MapTokenRepository(),
                    MapPasswordRepository(),
                    EmptyDiscovery,
                    keys,
                    scope,
                )
            awaitReady(viewModel)
            assertEquals(
                null,
                viewModel.deviceKeyInstallCommand(),
                "a malformed key line made a command",
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun theEditorsSavedDraftKeepsItsSshKey() {
        val draft =
            passwordDraft(password = "")
                .copy(authFlavor = AuthFlavor.SSH_KEY, keyId = "key-0123456789abcdef")
        // The editor's saved draft keeps the chosen key.
        val saved = with(HostDraftSaver) { SaverScope { true }.save(draft) }
        assertEquals(draft, HostDraftSaver.restore(saved!!), "round trip")
    }
}

private class FixedDeviceKeys(
    private val failure: Exception? = null,
    private val publicKey: String = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITest tntmux-android",
) : DeviceKeys {
    private val key = DeviceKeyInfo("SHA256:test", KeyStorage.KEYSTORE)
    private val saved = MutableStateFlow<DeviceKeyInfo?>(null)

    override suspend fun publicDeviceKey(): DeviceKeyAvailability {
        if (failure != null) return DeviceKeyAvailability.Unavailable
        saved.value = key
        return DeviceKeyAvailability.Available(publicKey)
    }

    override val savedDeviceKey: Flow<DeviceKeyInfo?> =
        if (failure == null) saved else flow { throw failure }
}

private class MapPasswordRepository : PasswordRepository {
    private val passwords = mutableMapOf<String, String>()

    /** Thrown by every read while set. */
    var readFailure: Exception? = null

    /** Saves and clears that succeed before every later one throws. */
    var writesBeforeFailure = Int.MAX_VALUE

    override suspend fun readPassword(hostId: String): String? {
        readFailure?.let { throw it }
        return passwords[hostId]
    }

    override suspend fun savePassword(
        hostId: String,
        password: String,
    ) {
        write()
        passwords[hostId] = password
    }

    override suspend fun clearPassword(hostId: String) {
        write()
        passwords.remove(hostId)
    }

    fun storedIds(): Set<String> = passwords.keys.toSet()

    private fun write() {
        if (writesBeforeFailure-- <= 0) throw java.io.IOException("store unavailable")
    }
}

private class FailingPasswordRepository : PasswordRepository {
    override suspend fun readPassword(hostId: String): String? = null

    override suspend fun savePassword(
        hostId: String,
        password: String,
    ): Unit = throw java.io.IOException("cipher unavailable")

    override suspend fun clearPassword(hostId: String) = Unit
}

private class MapHostRepository : HostRepository {
    private val mutex = Mutex()
    private val mutableCatalog = MutableStateFlow(HostCatalog())
    override val catalog: Flow<HostCatalog> = mutableCatalog

    /** Thrown by every upsert and delete while set. */
    var writeFailure: Exception? = null

    /** Awaited by every upsert and delete while set, before it writes. */
    var writeGate: CompletableDeferred<Unit>? = null

    override suspend fun snapshot(): HostCatalog = mutableCatalog.value

    override suspend fun upsert(host: SavedHost) {
        writeFailure?.let { throw it }
        writeGate?.await()
        mutex.withLock {
            val current = mutableCatalog.value
            mutableCatalog.value =
                current.copy(
                    hosts = sortedHosts(current.hosts.filterNot { it.id == host.id } + host),
                )
        }
    }

    override suspend fun delete(id: String) {
        writeFailure?.let { throw it }
        writeGate?.await()
        mutex.withLock {
            mutableCatalog.value =
                mutableCatalog.value.copy(
                    hosts = mutableCatalog.value.hosts.filterNot { it.id == id },
                )
        }
    }

    override suspend fun setFavorite(
        id: String,
        favorite: Boolean,
    ) = Unit
}

private class MapTokenRepository : TokenRepository {
    private val mutableConfigured = MutableStateFlow(false)
    override val configured: Flow<Boolean> = mutableConfigured

    override suspend fun readToken(): String? = null

    override suspend fun saveToken(token: String) {
        mutableConfigured.value = true
    }

    override suspend fun clearToken() {
        mutableConfigured.value = false
    }
}

private object EmptyDiscovery : DiscoveryService {
    override suspend fun discover(token: String): List<DeviceSuggestion> = emptyList()
}
