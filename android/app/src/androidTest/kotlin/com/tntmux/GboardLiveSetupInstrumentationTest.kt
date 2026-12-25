package com.tntmux

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.tntmux.core.connections.toCoreHostConfig
import com.tntmux.core.data.WorkspaceStores
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.connectionFingerprint
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Seeds the app for the live Gboard nightly (docs/keyboard.md, "Live Gboard nightly"): one tile of
 * the SSH harness's shell, focused (the shell reads its state from `--bench tiles`), with Keyboard
 * suggestions on. The shell then starts the activity, and `scripts/android/gboard-trace.py live`
 * drives the real keyboard.
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class GboardLiveSetupInstrumentationTest {
    @Test
    fun testSeedFocusedTileWithKeyboardSuggestions() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val host =
            SavedHost(
                "gboard-host",
                "Gboard harness",
                args.getString("gboardHarnessAddress") ?: "10.0.2.2",
                args.getString("gboardHarnessPort")!!.toInt(),
                "tntmux",
                AuthFlavor.SSH_KEY,
                keyId = importHarnessKey(args.getString("gboardHarnessIdentity")!!),
            )
        val services = instrumentation.targetContext.appGraph
        services.hostRepository.upsert(host)
        val session =
            withContext(Dispatchers.IO) { services.core.listSessions(host.toCoreHostConfig(), "") }
                .first { it.id == args.getString("gboardSessionId")!!.toULong() }
        val identity = session.identity
        val tile =
            SavedTile(
                "gboard",
                host.id,
                host.connectionFingerprint(),
                session.id,
                SessionTargetIdentity(
                    identity.serverPid,
                    identity.serverStarted,
                    identity.sessionCreated,
                ),
                args.getString("gboardWindow")!!.toULong(),
                args.getString("gboardPane")!!.toULong(),
                label = "Gboard",
            )
        val saved = SavedCollection(tiles = listOf(tile), focusedTileId = "gboard")
        val job = SupervisorJob()
        val repo =
            WorkspaceStores.create(
                File(
                    instrumentation.targetContext.applicationContext.filesDir,
                    "datastore/collection.json",
                ),
                CoroutineScope(job + Dispatchers.IO),
            )
        try {
            repo.preferences.update { it.copy(keyboardSuggestions = true) }
            assertEquals(saved, repo.collection.update { saved })
        } finally {
            job.cancel()
            job.join()
        }
        withContext(Dispatchers.IO) { services.core.suspend() }
    }
}
