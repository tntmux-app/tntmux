package com.tntmux

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.tntmux.core.connections.toCoreHostConfig
import com.tntmux.core.data.HostCatalogCodec
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.connectionFingerprint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Seeds production DataStore for shell-driven process-death tests. The shell uses Android's
 * uiautomator to navigate the real activity, backgrounds it, runs `am kill`, and inspects the
 * freshly restored process. Keeping Activity launch outside instrumentation avoids ActivityScenario
 * teardown erasing the task state under test.
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class SessionRouteProcessDeathSetupInstrumentationTest {
    private val instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun testSeedPersistentCollection() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        // The emulator's host loopback, or a device's adb reverse (run-device-tests.sh).
        val host =
            SavedHost(
                "collection-host",
                "Collection harness",
                args.getString("harnessAddress") ?: "10.0.2.2",
                args.getString("harnessPort")!!.toInt(),
                "tntmux",
                AuthFlavor.SSH_KEY,
                keyId = importHarnessKey(args.getString("harnessIdentity")!!),
            )
        val services = instrumentation.targetContext.appGraph
        services.hostRepository.upsert(host)
        val sessions =
            withContext(Dispatchers.IO) { services.core.listSessions(host.toCoreHostConfig(), "") }
        // Labelled, so the shell finds each tile on screen by a name of its own (its title is
        // "label · window").
        fun tile(
            id: String,
            label: String,
            bounds: com.tntmux.core.model.TileRect,
            sessionArg: String,
            windowArg: String,
            paneArg: String,
        ): com.tntmux.core.model.SavedTile {
            val session = sessions.first { it.id == args.getString(sessionArg)!!.toULong() }
            val identity = session.identity
            return com.tntmux.core.model.SavedTile(
                id,
                host.id,
                host.connectionFingerprint(),
                session.id,
                com.tntmux.core.model.SessionTargetIdentity(
                    identity.serverPid,
                    identity.serverStarted,
                    identity.sessionCreated,
                ),
                args.getString(windowArg)!!.toULong(),
                args.getString(paneArg)!!.toULong(),
                bounds = bounds,
                label = label,
            )
        }
        // collection-main sits inside the saved viewport while collection-hidden and
        // collection-sibling cascade far off-screen, so cold start and restart prove off-screen
        // tiles stay unattached until located, and locating collection-hidden exposes
        // collection-sibling's edge too.
        val saved =
            com.tntmux.core.model.SavedCollection(
                viewport = com.tntmux.core.model.DesktopViewport(0f, 0f, 1f),
                tiles =
                    listOf(
                        tile(
                            "collection-main",
                            "Collection main",
                            com.tntmux.core.model.TileRect(0f, 0f, 640f, 480f),
                            "sessionId",
                            "mainWindow",
                            "mainPane",
                        ),
                        tile(
                            "collection-hidden",
                            "Collection hidden",
                            com.tntmux.core.model.TileRect(5_000f, 0f, 640f, 480f),
                            "sessionId",
                            "tileWindow",
                            "tilePane",
                        ),
                        tile(
                            "collection-sibling",
                            "Collection sibling",
                            com.tntmux.core.model.TileRect(5_032f, 32f, 640f, 480f),
                            "hiddenSession",
                            "hiddenWindow",
                            "hiddenPane",
                        ),
                    ),
                focusedTileId = "collection-main",
            )
        val job = kotlinx.coroutines.SupervisorJob()
        val repo =
            com.tntmux.core.data.WorkspaceStores.create(
                java.io.File(
                    instrumentation.targetContext.applicationContext.filesDir,
                    "datastore/collection.json",
                ),
                kotlinx.coroutines.CoroutineScope(job + Dispatchers.IO),
            )
        try {
            assertEquals(saved, repo.collection.update { saved })
        } finally {
            job.cancel()
            job.join()
        }
        withContext(Dispatchers.IO) { services.core.suspend() }
    }

    @Test
    fun testSeedSelectedRouteCatalog() {
        val host = harnessHost()
        seed(host)
        val stored = snapshot()
        assertEquals(listOf(host.id), stored.hosts.map(SavedHost::id))
    }

    @Test
    fun testSeedMissingRouteCatalogAndFallbackSnapshot() {
        val host = harnessHost()
        val fallback =
            host.copy(
                id = "fallback-sentinel",
                displayName = "Fallback sentinel",
                port = if (host.port < 65_535) host.port + 1 else host.port - 1,
            )
        seed(host, fallback)
        val stored = snapshot()
        assertEquals(setOf(host.id, fallback.id), stored.hosts.map(SavedHost::id).toSet())

        val fallbackSnapshot = instrumentation.targetContext.filesDir.resolve("fallback-hosts.json")
        fallbackSnapshot.writeBytes(HostCatalogCodec.encode(HostCatalog(hosts = listOf(fallback))))
        assertTrue("fallback catalog snapshot was not written", fallbackSnapshot.isFile)
    }

    private fun seed(vararg hosts: SavedHost) {
        val services = instrumentation.targetContext.appGraph
        runBlocking {
            withContext(Dispatchers.IO) {
                hosts.forEach { services.hostRepository.upsert(it) }
            }
        }
    }

    private fun snapshot(): HostCatalog {
        val services = instrumentation.targetContext.appGraph
        return runBlocking { withContext(Dispatchers.IO) { services.hostRepository.snapshot() } }
    }

    private fun harnessHost(): SavedHost {
        val arguments = InstrumentationRegistry.getArguments()
        val port =
            requireNotNull(arguments.getString("harnessPort")) { "harnessPort missing" }.toInt()
        val identity =
            requireNotNull(arguments.getString("harnessIdentity")) { "harnessIdentity missing" }
        check(instrumentation.targetContext.filesDir.resolve("host_pins").isFile) {
            "the harness host_pins is missing"
        }
        return SavedHost(
            id = "sessions-harness",
            displayName = "Sessions harness",
            address = arguments.getString("harnessAddress") ?: "10.0.2.2",
            port = port,
            user = "tntmux",
            authFlavor = AuthFlavor.SSH_KEY,
            keyId = importHarnessKey(identity),
        )
    }
}
