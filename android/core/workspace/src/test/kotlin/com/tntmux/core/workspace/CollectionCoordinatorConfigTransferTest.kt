package com.tntmux.core.workspace

import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.ConfigBackup
import com.tntmux.core.model.ConfigBackupCodec
import com.tntmux.core.model.ConfigBackupError
import com.tntmux.core.model.ConfigBackupException
import com.tntmux.core.model.ConfigImportMode
import com.tntmux.core.model.ConfigImportOutcome
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.model.matchesHost
import com.tntmux.core.testing.CollectionFixture
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.twoTileCollection
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CollectionCoordinatorConfigTransferTest {
    private val secondHost =
        SavedHost(
            id = "second-host",
            displayName = "Second",
            address = "second.example.net",
            port = 22,
            user = "alice",
            authFlavor = AuthFlavor.TAILSCALE_SSH,
        )

    private fun tileFor(host: SavedHost, id: String, sessionId: ULong, windowId: ULong) =
        SavedTile(
            id = id,
            hostId = host.id,
            hostFingerprint = host.connectionFingerprint(),
            sessionId = sessionId,
            identity = identity,
            windowId = windowId,
            bounds = TileRect(0f, 0f, 200f, 200f),
        )

    @Test
    fun exportConfigSnapshotsAllThreeStoresAndClearsAutoSendCrashReports() = runTest {
        val f = CollectionFixture(this, twoTileCollection(), useDefaultIds = true)
        f.preferences.saved =
            SavedPreferences(scaleTilesOnResize = true, autoSendCrashReports = true)
        f.owner.foregroundEntry(deliberate = false)
        runCurrent()

        val bytes = f.owner.exportConfig()
        val decoded = ConfigBackupCodec.decode(bytes)
        assertEquals(f.catalog.value.hosts, decoded.hosts.hosts)
        assertEquals(twoTileCollection(), decoded.workspace)
        assertTrue(decoded.preferences.scaleTilesOnResize)
        assertFalse(decoded.preferences.autoSendCrashReports)
        f.finish()
    }

    @Test
    fun transferRefusesBeforeLoadAndDuringExit() = runTest {
        val f = CollectionFixture(this, twoTileCollection(), useDefaultIds = true)
        var unavailableBeforeLoad = false
        try {
            f.owner.exportConfig()
        } catch (_: ConfigTransferUnavailableException) {
            unavailableBeforeLoad = true
        }
        assertTrue(unavailableBeforeLoad)

        var importBeforeLoad = false
        try {
            f.owner.importConfig(ConfigBackup(), ConfigImportMode.MERGE)
        } catch (_: ConfigTransferUnavailableException) {
            importBeforeLoad = true
        }
        assertTrue(importBeforeLoad)

        f.owner.foregroundEntry(deliberate = false)
        runCurrent()
        f.repo.gateOnWrite = f.repo.writes + 1
        f.repo.writeGate = CompletableDeferred()
        f.owner.exit()
        runCurrent()
        assertTrue(f.owner.state.value.exiting)

        val exportDuringExit = async {
            try {
                f.owner.exportConfig()
                false
            } catch (_: ConfigTransferUnavailableException) {
                true
            }
        }
        val importDuringExit = async {
            try {
                f.owner.importConfig(ConfigBackup(), ConfigImportMode.REPLACE)
                false
            } catch (_: ConfigTransferUnavailableException) {
                true
            }
        }
        runCurrent()
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertTrue(exportDuringExit.await())
        assertTrue(importDuringExit.await())
    }

    @Test
    fun replaceRetiresLiveControllersDrainsPoolWithoutExitAndReconnectsImportedTiles() = runTest {
        val f = CollectionFixture(this, twoTileCollection(), useDefaultIds = true)
        f.owner.foregroundEntry()
        runCurrent()
        assertNotNull(f.owner.controller("a"))
        assertNotNull(f.owner.controller("b"))
        f.owner.requestReveal("a")
        val versionBefore = f.owner.runtimeVersion.value
        val suspendsBefore = f.raw.suspendCalls

        // Imported host collides on existing host ID with a different address -> security remap.
        val importedHost =
            SavedHost(
                id = host().id,
                displayName = "Imported",
                address = "imported.example.net",
                port = 22,
                user = "bob",
                authFlavor = AuthFlavor.PASSWORD,
                passwordSaved = true,
            )
        val importedTile = tileFor(importedHost, "new-tile", sessionId = 42u, windowId = 2u)
        val backup =
            ConfigBackup(
                hosts = HostCatalog(hosts = listOf(importedHost)),
                workspace =
                    SavedCollection(
                        tiles = listOf(importedTile),
                        viewport = DesktopViewport(10f, 20f, 1.5f),
                        focusedTileId = "new-tile",
                        autoResume = false,
                    ),
                preferences = SavedPreferences(wholePixelRows = true, autoSendCrashReports = true),
            )

        val retainedCalls = mutableListOf<Set<String>>()
        f.retainedHostIds = retainedCalls
        val outcome = f.owner.importConfig(backup, ConfigImportMode.REPLACE)
        runCurrent()

        assertEquals(ConfigImportOutcome(ConfigImportMode.REPLACE, 1, 0, 1, 0), outcome)
        assertEquals(0L, f.owner.exits.value)
        assertTrue(f.owner.runtimeVersion.value > versionBefore)
        assertTrue(f.raw.suspendCalls > suspendsBefore)
        assertNull(f.owner.reveal.value)
        assertNull(f.owner.controller("a"))
        assertNull(f.owner.controller("b"))
        assertNotNull(f.owner.controller("new-tile"))
        assertTrue(f.owner.controller("new-tile")!!.state.value is TerminalUiState.Live)

        val storedHost = f.catalog.value.hosts.single()
        assertNotEquals(host().id, storedHost.id)
        assertEquals(listOf(setOf(storedHost.id)), retainedCalls)
        assertTrue(f.repo.saved.tiles.single().matchesHost(storedHost))
        assertTrue(f.repo.saved.autoResume)
        assertTrue(f.preferences.saved.wholePixelRows)
        assertFalse(f.preferences.saved.autoSendCrashReports)
        assertTrue(f.owner.settings.state.value.preferences.wholePixelRows)

        // A corrupt password store during Replace retention never fails Replace.
        f.retainHostsFailure = IOException("corrupt secrets store")
        val secondOutcome = f.owner.importConfig(backup, ConfigImportMode.REPLACE)
        runCurrent()
        assertEquals(ConfigImportOutcome(ConfigImportMode.REPLACE, 1, 0, 1, 0), secondOutcome)
        f.finish()
    }

    @Test
    fun mergeKeepsExistingLiveTilesUntouchedAndConnectsAddedTiles() = runTest {
        val f = CollectionFixture(this, twoTileCollection(), useDefaultIds = true)
        f.owner.foregroundEntry()
        runCurrent()
        val controllerA = f.owner.controller("a")!!
        val controllerB = f.owner.controller("b")!!
        val opensBefore = f.raw.openCalls

        val addedTile = tileFor(secondHost, "c", sessionId = 42u, windowId = 2u)
        val backup =
            ConfigBackup(
                hosts = HostCatalog(hosts = listOf(host(), secondHost)),
                workspace = SavedCollection(tiles = listOf(addedTile)),
                preferences = SavedPreferences(limitOutputFrameRate = true),
            )

        val retainedCalls = mutableListOf<Set<String>>()
        f.retainedHostIds = retainedCalls
        val outcome = f.owner.importConfig(backup, ConfigImportMode.MERGE)
        runCurrent()

        assertEquals(ConfigImportOutcome(ConfigImportMode.MERGE, 1, 1, 1, 0), outcome)
        assertTrue(retainedCalls.isEmpty())
        assertSame(controllerA, f.owner.controller("a"))
        assertSame(controllerB, f.owner.controller("b"))
        assertNotNull(f.owner.controller("c"))
        assertTrue(f.owner.controller("c")!!.state.value is TerminalUiState.Live)
        assertEquals(opensBefore + 1, f.raw.openCalls)
        assertEquals(2, f.catalog.value.hosts.size)
        assertTrue(f.owner.settings.state.value.preferences.limitOutputFrameRate)
        f.finish()
    }

    @Test
    fun partialPersistenceFailuresRollBackEarlierStoresAndReconnectReplace() = runTest {
        val f = CollectionFixture(this, twoTileCollection(), useDefaultIds = true)
        f.preferences.saved = SavedPreferences(scaleTilesOnResize = true)
        f.owner.foregroundEntry()
        runCurrent()
        val originalHosts = f.catalog.value.hosts
        val originalPrefs = f.preferences.saved
        val originalCollection = f.repo.saved

        val backup =
            ConfigBackup(
                hosts = HostCatalog(hosts = listOf(secondHost)),
                workspace =
                    SavedCollection(
                        tiles = listOf(tileFor(secondHost, "c", sessionId = 42u, windowId = 2u)),
                    ),
                preferences = SavedPreferences(wholePixelRows = true),
            )

        // Step 1 failure: hosts.replaceAll throws -> nothing changes, retention is never called,
        // and Replace reconnects local tiles.
        val retainedCalls = mutableListOf<Set<String>>()
        f.retainedHostIds = retainedCalls
        f.hostReplaceFailure = IOException("hosts disk full")
        var step1Failed = false
        try {
            f.owner.importConfig(backup, ConfigImportMode.REPLACE)
        } catch (_: IOException) {
            step1Failed = true
        }
        runCurrent()
        assertTrue(step1Failed)
        assertTrue(retainedCalls.isEmpty())
        assertEquals(originalHosts, f.catalog.value.hosts)
        assertEquals(originalPrefs, f.preferences.saved)
        assertEquals(originalCollection, f.repo.saved)
        assertNotNull(f.owner.controller("a"))
        f.hostReplaceFailure = null

        // Step 2 failure: preferences.update throws -> rolls back hosts and reconnects local tiles.
        f.preferences.writeFailure = IOException("prefs disk full")
        var step2Failed = false
        try {
            f.owner.importConfig(backup, ConfigImportMode.REPLACE)
        } catch (_: IOException) {
            step2Failed = true
        }
        runCurrent()
        assertTrue(step2Failed)
        assertTrue(retainedCalls.isEmpty())
        assertEquals(originalHosts, f.catalog.value.hosts)
        assertEquals(originalPrefs, f.preferences.saved)
        assertEquals(originalCollection, f.repo.saved)
        assertNotNull(f.owner.controller("a"))
        f.preferences.writeFailure = null

        // Post-drain failure before commit (snapshot throws after drain): recovery reconnect does
        // not mask the original failure even when reconnect also fails.
        val suspendGate = CompletableDeferred<Unit>()
        f.raw.suspendGate = suspendGate
        val postDrainImport = async {
            try {
                f.owner.importConfig(backup, ConfigImportMode.REPLACE)
                null
            } catch (error: IOException) {
                error
            }
        }
        runCurrent()
        f.hostFailure = IOException("post-drain host read failed")
        suspendGate.complete(Unit)
        runCurrent()
        assertEquals("post-drain host read failed", postDrainImport.await()?.message)
        f.hostFailure = null
        f.raw.suspendGate = null
        f.owner.resume()
        runCurrent()

        // Step 3 failure: collection repository.update throws -> rolls back preferences AND hosts.
        f.repo.writeFailure = IOException("collection disk full")
        var step3Failed = false
        try {
            f.owner.importConfig(backup, ConfigImportMode.MERGE)
        } catch (_: IOException) {
            step3Failed = true
        }
        runCurrent()
        assertTrue(step3Failed)
        assertEquals(originalHosts, f.catalog.value.hosts)
        assertEquals(originalPrefs, f.preferences.saved)
        assertEquals(originalCollection, f.repo.saved)
        f.repo.writeFailure = null
        f.finish()
    }

    @Test
    fun invalidBackupFailsBeforeRetiringLiveControllers() = runTest {
        val f = CollectionFixture(this, twoTileCollection(), useDefaultIds = true)
        f.owner.foregroundEntry()
        runCurrent()
        val controllerA = f.owner.controller("a")!!
        val suspendsBefore = f.raw.suspendCalls

        var error: ConfigBackupException? = null
        try {
            f.owner.importConfig(
                ConfigBackup(workspace = SavedCollection(focusedTileId = "missing")),
                ConfigImportMode.REPLACE,
            )
        } catch (e: ConfigBackupException) {
            error = e
        }
        assertEquals(ConfigBackupError.INVALID_WORKSPACE, error?.reason)
        assertSame(controllerA, f.owner.controller("a"))
        assertEquals(suspendsBefore, f.raw.suspendCalls)
        f.finish()
    }

    @Test
    fun replaceHandlesConcurrentExitDuringDrainAndFailedDrainWithoutWriting() = runTest {
        val f = CollectionFixture(this, twoTileCollection(), useDefaultIds = true)
        f.owner.foregroundEntry()
        runCurrent()
        val originalHosts = f.catalog.value.hosts
        val suspendGate = CompletableDeferred<Unit>()
        f.raw.suspendGate = suspendGate

        val backup = ConfigBackup(hosts = HostCatalog(hosts = listOf(secondHost)))
        val importJob = async {
            try {
                f.owner.importConfig(backup, ConfigImportMode.REPLACE)
                false
            } catch (_: ConfigTransferUnavailableException) {
                true
            }
        }
        runCurrent()
        // Concurrent Exit during drain must not deadlock on ExitBarrier and must cancel import.
        f.owner.exit()
        runCurrent()
        suspendGate.complete(Unit)
        runCurrent()
        assertTrue(importJob.await())
        assertEquals(originalHosts, f.catalog.value.hosts)
        assertEquals(1L, f.owner.exits.value)

        // Failed drain cancels Replace before writing hosts.
        val f2 = CollectionFixture(this, SavedCollection(autoResume = false), useDefaultIds = true)
        f2.owner.foregroundEntry(deliberate = false)
        runCurrent()
        f2.raw.suspendGate = CompletableDeferred()
        val failedImport = async {
            try {
                f2.owner.importConfig(backup, ConfigImportMode.REPLACE)
                false
            } catch (_: IllegalStateException) {
                true
            }
        }
        runCurrent()
        advanceTimeBy(6_001)
        runCurrent()
        assertTrue(failedImport.await())
        assertEquals(listOf(host()), f2.catalog.value.hosts)
        f2.raw.suspendGate!!.complete(Unit)
        runCurrent()
    }

    @Test
    fun drainWindowGuardsOverlappingTransfersCommandsAndBackgroundReconnect() = runTest {
        val f = CollectionFixture(this, twoTileCollection(), useDefaultIds = true)
        f.owner.foregroundEntry()
        runCurrent()
        val suspendGate = CompletableDeferred<Unit>()
        f.raw.suspendGate = suspendGate

        val backup =
            ConfigBackup(
                hosts = HostCatalog(hosts = listOf(secondHost)),
                workspace =
                    SavedCollection(
                        tiles = listOf(tileFor(secondHost, "c", sessionId = 42u, windowId = 2u)),
                    ),
            )
        val importJob = async { f.owner.importConfig(backup, ConfigImportMode.REPLACE) }
        runCurrent()

        // Overlapping export and import during drain fail cleanly.
        var overlapExportFailed = false
        try {
            f.owner.exportConfig()
        } catch (_: ConfigTransferUnavailableException) {
            overlapExportFailed = true
        }
        assertTrue(overlapExportFailed)

        var overlapImportFailed = false
        try {
            f.owner.importConfig(backup, ConfigImportMode.MERGE)
        } catch (_: ConfigTransferUnavailableException) {
            overlapImportFailed = true
        }
        assertTrue(overlapImportFailed)

        // Concurrent workspace command during drain returns false without mutating or setting
        // error.
        val blockedCommand = f.owner.focus("a")
        runCurrent()
        assertFalse(blockedCommand.await())
        assertNull(f.owner.state.value.error)

        // Backgrounding mid-import defers connect until returning to the foreground.
        f.owner.backgrounded()
        suspendGate.complete(Unit)
        runCurrent()
        val outcome = importJob.await()
        assertEquals(ConfigImportOutcome(ConfigImportMode.REPLACE, 1, 0, 1, 0), outcome)
        assertNull(f.owner.controller("c"))

        // Returning to foreground reconnects the deferred imported tile immediately.
        f.owner.foregroundEntry()
        runCurrent()
        assertNotNull(f.owner.controller("c"))
        assertTrue(f.owner.controller("c")!!.state.value is TerminalUiState.Live)
        f.finish()
    }
}
