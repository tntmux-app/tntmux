package com.tntmux

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.tntmux.core.connections.SessionService
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.ConfigBackup
import com.tntmux.core.model.ConfigBackupCodec
import com.tntmux.core.model.ConfigBackupError
import com.tntmux.core.model.ConfigBackupException
import com.tntmux.core.model.ConfigImportMode
import com.tntmux.core.model.ConfigImportOutcome
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.MAX_CONFIG_BACKUP_BYTES
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.SessionListTestTrust
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.core.testing.unavailableSessionRecovery
import com.tntmux.core.workspace.ConfigTransferUnavailableException
import com.tntmux.core.workspace.WorkspaceConfigTransfer
import com.tntmux.feature.desktop.TilePicker
import com.tntmux.feature.sessions.SessionListViewModelFactory
import com.tntmux.feature.settings.ConfigTransferFailure
import com.tntmux.feature.settings.ConfigTransferStatus
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class AppConfigTransferTest : AppRobolectricHostTest() {
    @Test
    fun fileNameFormatsIsoDate() {
        assertEquals(
            "tntmux-config-2026-04-15.json",
            configBackupFileName(LocalDate.of(2026, 4, 15)),
        )
        assertTrue(
            configBackupFileName().matches(Regex("""tntmux-config-\d{4}-\d{2}-\d{2}\.json""")),
        )
    }

    @Test
    fun writeConfigBackupUsesWtFallsBackToWAndRejectsUnopenableUris() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("config-write").toFile()
        ConfigWriteTestProvider.targetDir = dir
        try {
            Robolectric.buildContentProvider(ConfigWriteTestProvider::class.java)
                .create("config.write.test")
            val resolver = RuntimeEnvironment.getApplication().contentResolver
            val payload = "backup-payload".encodeToByteArray()

            // Normal `"wt"` path using default IO dispatcher.
            val wtUri = Uri.parse("content://config.write.test/wt")
            writeConfigBackup(resolver, wtUri, payload)
            assertEquals("backup-payload", File(dir, "wt.json").readText())

            // Provider rejecting `"wt"` falls back to `"w"`.
            val fallbackUri = Uri.parse("content://config.write.test/w-only")
            writeConfigBackup(resolver, fallbackUri, payload, Dispatchers.Unconfined)
            assertEquals("backup-payload", File(dir, "w-only.json").readText())

            // Provider returning null for both modes throws IOException.
            val nullUri = Uri.parse("content://config.write.test/null")
            var failed = false
            try {
                writeConfigBackup(resolver, nullUri, payload, Dispatchers.Unconfined)
            } catch (_: IOException) {
                failed = true
            }
            assertTrue(failed)
        } finally {
            ConfigWriteTestProvider.targetDir = null
            dir.deleteRecursively()
        }
    }

    @Test
    fun readConfigBackupEnforcesSizeBoundAndDecodesOrReportsErrors() = runBlocking {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val validBytes =
            ConfigBackupCodec.encode(
                HostCatalog(hosts = listOf(host())),
                SavedCollection(),
                SavedPreferences(wholePixelRows = true),
            )
        val okUri = Uri.parse("content://config.read.test/ok")
        shadowOf(resolver).registerInputStream(okUri, ByteArrayInputStream(validBytes))
        val decoded = readConfigBackup(resolver, okUri)
        assertTrue(decoded.preferences.wholePixelRows)

        val largeUri = Uri.parse("content://config.read.test/large")
        shadowOf(resolver)
            .registerInputStream(
                largeUri,
                ByteArrayInputStream(ByteArray(MAX_CONFIG_BACKUP_BYTES + 1)),
            )
        val tooLarge =
            assertThrows(ConfigBackupException::class.java) {
                runBlocking { readConfigBackup(resolver, largeUri, Dispatchers.Unconfined) }
            }
        assertEquals(ConfigBackupError.TOO_LARGE, tooLarge.reason)

        val badJsonUri = Uri.parse("content://config.read.test/bad")
        shadowOf(resolver)
            .registerInputStream(badJsonUri, ByteArrayInputStream("{broken".encodeToByteArray()))
        val badJson =
            assertThrows(ConfigBackupException::class.java) {
                runBlocking { readConfigBackup(resolver, badJsonUri, Dispatchers.Unconfined) }
            }
        assertEquals(ConfigBackupError.MALFORMED_JSON, badJson.reason)

        Robolectric.buildContentProvider(ConfigWriteTestProvider::class.java)
            .create("config.read.null")
        val missingUri = Uri.parse("content://config.read.null/null")
        var missingFailed = false
        try {
            readConfigBackup(resolver, missingUri, Dispatchers.Unconfined)
        } catch (_: IOException) {
            missingFailed = true
        }
        assertTrue(missingFailed)
    }

    @Test
    fun controllerMapsAllExportImportAndErrorPathsAndGuardsBusyReentry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val validBytes =
            ConfigBackupCodec.encode(
                HostCatalog(hosts = listOf(host())),
                SavedCollection(),
                SavedPreferences(),
            )
        var exportAction: suspend () -> ByteArray = { validBytes }
        var importAction: suspend (ConfigBackup, ConfigImportMode) -> ConfigImportOutcome =
            { _, mode ->
                ConfigImportOutcome(mode, 1, 0, 0, 0)
            }
        val transfer =
            object : WorkspaceConfigTransfer {
                override suspend fun exportConfig(): ByteArray = exportAction()

                override suspend fun importConfig(
                    backup: ConfigBackup,
                    mode: ConfigImportMode,
                ): ConfigImportOutcome = importAction(backup, mode)
            }
        val controller =
            AppConfigTransferController(
                transfer = transfer,
                resolver = resolver,
                scope = CoroutineScope(dispatcher),
                ioDispatcher = dispatcher,
            )

        // No-op when no pending backup.
        controller.selectMode(ConfigImportMode.REPLACE)
        controller.confirmImport()
        assertNull(controller.uiState.value.pendingImport)

        // Export write failure (unregistered content URI returns FileNotFoundException).
        val failWriteUri = Uri.parse("content://config.ctrl.test/fail-write")
        controller.exportTo(failWriteUri)
        advanceUntilIdle()
        assertEquals(
            ConfigTransferStatus.Failed(ConfigTransferFailure.WriteFailed),
            controller.uiState.value.status,
        )

        // Export unavailable, backup exception, and generic exception.
        exportAction = { throw ConfigTransferUnavailableException() }
        controller.exportTo(failWriteUri)
        advanceUntilIdle()
        assertEquals(
            ConfigTransferStatus.Failed(ConfigTransferFailure.NotReady),
            controller.uiState.value.status,
        )

        exportAction = {
            throw ConfigBackupException(ConfigBackupError.TOO_LARGE, "too large")
        }
        controller.exportTo(failWriteUri)
        advanceUntilIdle()
        assertEquals(
            ConfigTransferStatus.Failed(ConfigTransferFailure.Backup(ConfigBackupError.TOO_LARGE)),
            controller.uiState.value.status,
        )

        exportAction = { throw IOException("boom") }
        controller.exportTo(failWriteUri)
        advanceUntilIdle()
        assertEquals(
            ConfigTransferStatus.Failed(ConfigTransferFailure.ExportFailed),
            controller.uiState.value.status,
        )

        // Busy guard blocks overlapping export/import/select/dismiss/confirm calls.
        val gate = CompletableDeferred<ByteArray>()
        exportAction = { gate.await() }
        val okWriteUri = Uri.parse("content://config.ctrl.test/ok-write")
        val out = ByteArrayOutputStream()
        shadowOf(resolver).registerOutputStream(okWriteUri, out)
        controller.exportTo(okWriteUri)
        assertTrue(controller.uiState.value.busy)
        controller.exportTo(okWriteUri)
        controller.loadImport(okWriteUri)
        controller.selectMode(ConfigImportMode.REPLACE)
        controller.dismissImport()
        controller.confirmImport()
        gate.complete(validBytes)
        advanceUntilIdle()
        assertEquals(ConfigTransferStatus.Exported, controller.uiState.value.status)
        assertEquals(validBytes.decodeToString(), out.toByteArray().decodeToString())

        // Load import: read failure & backup error.
        controller.loadImport(Uri.parse("content://config.ctrl.test/missing"))
        advanceUntilIdle()
        assertEquals(
            ConfigTransferStatus.Failed(ConfigTransferFailure.ReadFailed),
            controller.uiState.value.status,
        )

        val badUri = Uri.parse("content://config.ctrl.test/bad-json")
        shadowOf(resolver)
            .registerInputStream(badUri, ByteArrayInputStream("{}".encodeToByteArray()))
        controller.loadImport(badUri)
        advanceUntilIdle()
        assertEquals(
            ConfigTransferStatus.Failed(
                ConfigTransferFailure.Backup(ConfigBackupError.UNSUPPORTED_FORMAT),
            ),
            controller.uiState.value.status,
        )

        // Load import -> select mode -> dismiss -> reload -> confirm errors & success.
        val okReadUri = Uri.parse("content://config.ctrl.test/ok-read")
        fun reloadValid() {
            shadowOf(resolver).registerInputStream(okReadUri, ByteArrayInputStream(validBytes))
            controller.loadImport(okReadUri)
            advanceUntilIdle()
            assertNotNull(controller.uiState.value.pendingImport)
        }

        reloadValid()
        controller.selectMode(ConfigImportMode.REPLACE)
        assertEquals(ConfigImportMode.REPLACE, controller.uiState.value.importMode)
        controller.dismissImport()
        assertNull(controller.uiState.value.pendingImport)

        reloadValid()
        importAction = { _, _ -> throw ConfigTransferUnavailableException() }
        controller.confirmImport()
        advanceUntilIdle()
        assertEquals(
            ConfigTransferStatus.Failed(ConfigTransferFailure.NotReady),
            controller.uiState.value.status,
        )

        reloadValid()
        importAction = { _, _ ->
            throw ConfigBackupException(ConfigBackupError.INVALID_HOSTS, "bad hosts")
        }
        controller.confirmImport()
        advanceUntilIdle()
        assertEquals(
            ConfigTransferStatus.Failed(
                ConfigTransferFailure.Backup(ConfigBackupError.INVALID_HOSTS),
            ),
            controller.uiState.value.status,
        )

        reloadValid()
        importAction = { _, _ -> throw IOException("io") }
        controller.confirmImport()
        advanceUntilIdle()
        assertEquals(
            ConfigTransferStatus.Failed(ConfigTransferFailure.ImportFailed),
            controller.uiState.value.status,
        )

        reloadValid()
        val importGate = CompletableDeferred<ConfigImportOutcome>()
        importAction = { _, _ -> importGate.await() }
        controller.confirmImport()
        assertTrue(controller.uiState.value.busy)
        controller.confirmImport()
        importGate.complete(ConfigImportOutcome(ConfigImportMode.MERGE, 1, 0, 0, 0))
        advanceUntilIdle()
        assertEquals(
            ConfigTransferStatus.Imported(ConfigImportOutcome(ConfigImportMode.MERGE, 1, 0, 0, 0)),
            controller.uiState.value.status,
        )

        // Cancelling mid-flight clears `busy` in `finally` across export, loadImport, and
        // confirmImport. Use a separate `ioDispatcher` so `withContext` always suspends.
        val cancelScope = CoroutineScope(SupervisorJob() + dispatcher)
        val cancelIoDispatcher = StandardTestDispatcher(testScheduler)
        val cancelController =
            AppConfigTransferController(
                transfer = transfer,
                resolver = resolver,
                scope = cancelScope,
                ioDispatcher = cancelIoDispatcher,
            )
        val exportCancelGate = CompletableDeferred<ByteArray>()
        exportAction = { exportCancelGate.await() }
        cancelController.exportTo(okWriteUri)
        assertTrue(cancelController.uiState.value.busy)
        cancelScope.coroutineContext.cancelChildren()
        advanceUntilIdle()
        assertTrue(!cancelController.uiState.value.busy)

        // Cancel during `writeConfigBackup` after `exportConfig` finishes.
        exportAction = { validBytes }
        cancelController.exportTo(okWriteUri)
        assertTrue(cancelController.uiState.value.busy)
        cancelScope.coroutineContext.cancelChildren()
        advanceUntilIdle()
        assertTrue(!cancelController.uiState.value.busy)

        // Cancel during `loadImport`.
        shadowOf(resolver).registerInputStream(okReadUri, ByteArrayInputStream(validBytes))
        cancelController.loadImport(okReadUri)
        assertTrue(cancelController.uiState.value.busy)
        cancelScope.coroutineContext.cancelChildren()
        advanceUntilIdle()
        assertTrue(!cancelController.uiState.value.busy)

        shadowOf(resolver).registerInputStream(okReadUri, ByteArrayInputStream(validBytes))
        cancelController.loadImport(okReadUri)
        advanceUntilIdle()
        assertNotNull(cancelController.uiState.value.pendingImport)
        val importCancelGate = CompletableDeferred<ConfigImportOutcome>()
        importAction = { _, _ -> importCancelGate.await() }
        cancelController.confirmImport()
        assertTrue(cancelController.uiState.value.busy)
        cancelScope.coroutineContext.cancelChildren()
        advanceUntilIdle()
        assertTrue(!cancelController.uiState.value.busy)
    }

    @Test
    fun settingsRouteWiresSafExportAndImportEndToEnd() {
        val f = SavedNavigationFixture(twoTileCollection().copy(autoResume = false))
        try {
            f.render()
            compose.waitUntil(2_000) { f.desktopShown }
            f.request(DesktopRequest.Settings)
            compose.onNodeWithText("Backup & restore").performScrollTo().assertIsDisplayed()

            // Cancel export picker -> no status message shown.
            compose.onNodeWithText("Export configuration").performScrollTo().performClick()
            val cancelledExport = compose.runOnIdle {
                shadowOf(activity.get()).nextStartedActivityForResult
            }
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, cancelledExport.intent.action)
            assertEquals("application/json", cancelledExport.intent.type)
            assertTrue(
                cancelledExport.intent
                    .getStringExtra(Intent.EXTRA_TITLE)!!
                    .startsWith("tntmux-config-"),
            )
            compose.runOnIdle {
                shadowOf(activity.get())
                    .receiveResult(cancelledExport.intent, Activity.RESULT_CANCELED, null)
            }

            // Export configuration -> writes valid JSON backup via SAF.
            compose.onNodeWithText("Export configuration").performScrollTo().performClick()
            val exportPicker = compose.runOnIdle {
                shadowOf(activity.get()).nextStartedActivityForResult
            }
            val exportUri = Uri.parse("content://config.e2e.test/export.json")
            val exportedOut = ByteArrayOutputStream()
            compose.runOnIdle {
                shadowOf(activity.get().contentResolver)
                    .registerOutputStream(exportUri, exportedOut)
                shadowOf(activity.get())
                    .receiveResult(
                        exportPicker.intent,
                        Activity.RESULT_OK,
                        Intent().setData(exportUri),
                    )
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                exportedOut.size() > 0
            }
            compose
                .onNodeWithText(
                    "Configuration exported. Passwords, SSH keys, Tailscale token, and host-key pins are not included.",
                )
                .performScrollTo()
                .assertIsDisplayed()
            val exportedBackup = ConfigBackupCodec.decode(exportedOut.toByteArray())
            assertEquals(2, exportedBackup.hosts.hosts.size)
            assertEquals(2, exportedBackup.workspace.tiles.size)

            // Cancel import picker -> no dialog opened.
            compose.onNodeWithText("Import configuration").performScrollTo().performClick()
            val cancelledImport = compose.runOnIdle {
                shadowOf(activity.get()).nextStartedActivityForResult
            }
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, cancelledImport.intent.action)
            compose.runOnIdle {
                shadowOf(activity.get())
                    .receiveResult(cancelledImport.intent, Activity.RESULT_CANCELED, null)
            }

            // Import configuration -> preview -> Replace -> updates hosts, workspace, preferences.
            val replacementHost =
                SavedHost(
                    id = "replaced-host",
                    displayName = "Replaced",
                    address = "replaced.example.net",
                    port = 22,
                    user = "alice",
                    authFlavor = AuthFlavor.TAILSCALE_SSH,
                )
            val replacementTile =
                SavedTile(
                    id = "replaced-tile",
                    hostId = replacementHost.id,
                    hostFingerprint = replacementHost.connectionFingerprint(),
                    sessionId = 42u,
                    identity = identity,
                    windowId = 2u,
                )
            val importBytes =
                ConfigBackupCodec.encode(
                    HostCatalog(hosts = listOf(replacementHost)),
                    SavedCollection(tiles = listOf(replacementTile)),
                    SavedPreferences(wholePixelRows = true),
                )
            compose.onNodeWithText("Import configuration").performScrollTo().performClick()
            val importPicker = compose.runOnIdle {
                shadowOf(activity.get()).nextStartedActivityForResult
            }
            val importUri = Uri.parse("content://config.e2e.test/import.json")
            compose.runOnIdle {
                shadowOf(activity.get().contentResolver)
                    .registerInputStream(importUri, ByteArrayInputStream(importBytes))
                shadowOf(activity.get())
                    .receiveResult(
                        importPicker.intent,
                        Activity.RESULT_OK,
                        Intent().setData(importUri),
                    )
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose
                    .onNodeWithText("Backup contains 1 host and 1 open tile.")
                    .fetchSemanticsNodeOrNull() != null
            }
            // Rotation (full saved-state recreation) and Back+re-enter both preserve the
            // app-scoped preview dialog.
            f.restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithText("Backup contains 1 host and 1 open tile.").assertIsDisplayed()
            f.back()
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            f.request(DesktopRequest.Settings)
            compose.onNodeWithText("Backup contains 1 host and 1 open tile.").assertIsDisplayed()

            compose.onNodeWithText("Replace existing").performClick()
            compose.onNodeWithText("Import").performClick()
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.catalog.value.hosts == listOf(replacementHost)
            }
            compose
                .onNodeWithText("Configuration replaced: 1 host and 1 open tile.")
                .performScrollTo()
                .assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(listOf(replacementTile), f.repo.saved.tiles)
                assertTrue(f.preferencesRepo.saved.wholePixelRows)
            }
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            f.close()
        }
    }

    @Test
    fun settingsRouteOmitsBackupSectionWhenNoControllerProvided() {
        val f = SavedNavigationFixture(twoTileCollection().copy(autoResume = false))
        try {
            val picker =
                TilePicker(
                    RuntimeEnvironment.getApplication().resources,
                    f.owner,
                    PickerTargets(),
                    f.tasks,
                )
            val requests = MutableSharedFlow<DesktopRequest>(extraBufferCapacity = 2)
            content {
                MaterialTheme {
                    TntmuxNavigation(
                        hostsViewModel = f.hosts,
                        sessionViewModelFactory = { selected ->
                            SessionListViewModelFactory(
                                selected,
                                SessionService { emptyList() },
                                SessionListTestTrust,
                                ::unavailableSessionRecovery,
                            )
                        },
                        sshKeysViewModel = f.sshKeys,
                        terminalService = f.service,
                        onEnableNotifications = {},
                        collection = f.owner,
                        tilePicker = picker,
                        desktopRequests = requests,
                    )
                }
            }
            compose.runOnIdle {
                f.owner.foregroundEntry(deliberate = false)
                check(requests.tryEmit(DesktopRequest.Settings))
            }
            compose.onNodeWithText("Tiles").assertIsDisplayed()
            compose.onNodeWithText("Backup & restore").assertDoesNotExist()
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            f.close()
        }
    }
}

private fun androidx.compose.ui.test.SemanticsNodeInteraction.fetchSemanticsNodeOrNull() =
    runCatching {
        fetchSemanticsNode()
    }
    .getOrNull()

/**
 * Document provider test double for exercising `"wt"`, `"w"` fallback, and null-stream failures.
 */
class ConfigWriteTestProvider : ContentProvider() {
    companion object {
        var targetDir: File? = null
    }

    override fun onCreate() = true

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? {
        val dir = targetDir ?: return null
        return when (uri.lastPathSegment) {
            "wt" -> {
                val file = File(dir, "wt.json")
                AssetFileDescriptor(
                    ParcelFileDescriptor.open(
                        file,
                        ParcelFileDescriptor.MODE_CREATE or
                            ParcelFileDescriptor.MODE_TRUNCATE or
                            ParcelFileDescriptor.MODE_WRITE_ONLY,
                    ),
                    0,
                    AssetFileDescriptor.UNKNOWN_LENGTH,
                )
            }
            "w-only" -> {
                if (mode == "wt") throw FileNotFoundException("wt unsupported")
                val file = File(dir, "w-only.json")
                AssetFileDescriptor(
                    ParcelFileDescriptor.open(
                        file,
                        ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_WRITE_ONLY,
                    ),
                    0,
                    AssetFileDescriptor.UNKNOWN_LENGTH,
                )
            }
            else -> null
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0
}
