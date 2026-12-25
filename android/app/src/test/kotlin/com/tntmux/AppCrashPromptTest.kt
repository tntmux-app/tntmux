package com.tntmux

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.diagnostics.BreadcrumbSnapshot
import com.tntmux.diagnostics.CrashStore
import com.tntmux.diagnostics.SentryCrashReporter
import com.tntmux.diagnostics.SentryUploadResult
import com.tntmux.diagnostics.parseSentryDsn
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowActivityManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class AppCrashPromptTest : AppRobolectricHostTest() {
    @Test
    fun crashReportRouteBundlesCrashWithTier1DiagnosticsAndListsRecentCrashesInSupport() {
        val dir = Files.createTempDirectory("app-crash-test").toFile()
        val store = CrashStore(dir, clock = { 1_700_000_000_000L })
        val crashId =
            store.recordJvmCrash(
                threadName = "main",
                throwable = IllegalStateException("fatal test failure"),
                versionName = "0.0.1",
                versionCode = 1L,
                sdkInt = 37,
                abis = listOf("arm64-v8a"),
                breadcrumbs = BreadcrumbSnapshot(listOf("+0.500s activity.start"), 0L),
                pid = 4321,
            )!!
        val coordinator =
            AppCrashCoordinator(
                appContext = activity.get().applicationContext,
                store = store,
                executor = { it.run() },
            )
        val f = SavedNavigationFixture(twoTileCollection())
        try {
            assertNotNull(coordinator.unacknowledgedCrash.value)
            assertEquals(crashId, coordinator.unacknowledgedCrash.value!!.id)
            coordinator.onForegroundChanged(true)
            coordinator.onWorkspaceStateChanged("active", 2)

            f.render(crashes = coordinator)
            compose.waitUntil(2_000) { f.desktopShown }

            // Opening CrashReport acknowledges the crash and renders bundled crash + diagnostics.
            f.request(DesktopRequest.CrashReport(crashId))
            compose.onNodeWithText("Crash report").assertIsDisplayed()
            compose.waitUntil(2_000) {
                compose
                    .onAllNodesWithText("TNTmux crash report", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.runOnIdle { assertNull(coordinator.unacknowledgedCrash.value) }
            compose.onNodeWithText("Copy").performClick()
            compose.runOnIdle {
                val clipboard =
                    activity.get().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val text = clipboard.primaryClip!!.getItemAt(0).text.toString()
                assertTrue(text.contains("TNTmux crash report"))
                assertTrue(text.contains("fatal test failure"))
                assertTrue(text.contains("---\n\nTNTmux 0.0.1"))
            }

            // Recent crash reports remain accessible under Settings -> Support.
            compose.onNodeWithText("Back").performClick()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            f.request(DesktopRequest.Settings)
            compose.onNodeWithText("Diagnostics and bug reports").performScrollTo().performClick()
            compose.onNodeWithText("Recent crash reports").performScrollTo().assertIsDisplayed()
            compose
                .onNodeWithText("Crash: IllegalStateException", substring = true)
                .performScrollTo()
                .performClick()
            compose.onNodeWithText("Crash report").assertIsDisplayed()

            // An evicted or missing crashId still renders Tier 1 diagnostics without hanging.
            f.request(DesktopRequest.CrashReport("0000000000001-jvm-9.txt"))
            compose.waitUntil(2_000) {
                compose
                    .onAllNodesWithText("TNTmux 0.0.1", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            f.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun recentCrashItemFormatsAllKinds() {
        val zone = java.time.ZoneOffset.UTC
        val ts = 1_700_000_000_000L
        assertEquals(
            "Native crash: SIGSEGV",
            com.tntmux.diagnostics
                .CrashSummary("1", ts, "native", "SIGSEGV")
                .toRecentCrashItem(zone)
                .label,
        )
        assertEquals(
            "Native crash",
            com.tntmux.diagnostics
                .CrashSummary("2", ts, "native", "Native crash")
                .toRecentCrashItem(zone)
                .label,
        )
        assertEquals(
            "ANR: App not responding",
            com.tntmux.diagnostics
                .CrashSummary("3", ts, "anr", "App not responding")
                .toRecentCrashItem(zone)
                .label,
        )
        assertEquals(
            "Crash: OOM",
            com.tntmux.diagnostics
                .CrashSummary("4", ts, "crash", "OOM")
                .toRecentCrashItem(zone)
                .label,
        )
    }

    @Test
    fun suppressesPromptForPreUpgradeCrashesWhileKeepingRecentHistory() {
        val app = activity.get().applicationContext
        val am = app.getSystemService(ActivityManager::class.java)
        val shadowAm = shadowOf(am)
        val upgradeTime = 1_700_000_010_000L
        val dir = Files.createTempDirectory("app-crash-upgrade-test").toFile()
        try {
            @Suppress("DEPRECATION") val pkg = app.packageManager.getPackageInfo(app.packageName, 0)
            pkg.lastUpdateTime = upgradeTime
            shadowOf(app.packageManager).installPackage(pkg)

            val store = CrashStore(dir, clock = { upgradeTime - 8_000L })
            val preUpgradeJvmId =
                store.recordJvmCrash(
                    threadName = "main",
                    throwable = IllegalStateException("old version crash"),
                    versionName = "0.0.1",
                    versionCode = 1L,
                    sdkInt = 37,
                    abis = listOf("arm64-v8a"),
                    breadcrumbs = BreadcrumbSnapshot(emptyList(), 0L),
                    pid = 5101,
                )!!
            shadowAm.addApplicationExitInfo(
                ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                    .setProcessName(app.packageName)
                    .setPid(5102)
                    .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
                    .setStatus(11)
                    .setDescription("old native crash")
                    .setTimestamp(upgradeTime - 5_000L)
                    .build(),
            )

            val afterUpgrade =
                AppCrashCoordinator(
                    appContext = app,
                    store = store,
                    executor = { it.run() },
                )
            assertNull(afterUpgrade.unacknowledgedCrash.value)
            assertEquals(listOf(preUpgradeJvmId), afterUpgrade.recentCrashes.value.map { it.id })
            assertEquals(upgradeTime - 5_000L, store.readExitWatermark())

            // Opening an older report from recent crashes acknowledges it without affecting
            // subsequent post-upgrade crashes.
            afterUpgrade.acknowledge(preUpgradeJvmId)
            assertNull(afterUpgrade.unacknowledgedCrash.value)

            shadowAm.addApplicationExitInfo(
                ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                    .setProcessName(app.packageName)
                    .setPid(5103)
                    .setReason(ApplicationExitInfo.REASON_CRASH)
                    .setDescription("new version crash")
                    .setTimestamp(upgradeTime + 5_000L)
                    .build(),
            )
            val afterNewCrash =
                AppCrashCoordinator(
                    appContext = app,
                    store = store,
                    executor = { it.run() },
                )
            val newCrash = afterNewCrash.unacknowledgedCrash.value
            assertNotNull(newCrash)
            assertEquals("new version crash", newCrash!!.title)
            afterNewCrash.acknowledge(newCrash.id)
            assertNull(afterNewCrash.unacknowledgedCrash.value)
            assertEquals(
                listOf(newCrash.id, preUpgradeJvmId),
                afterNewCrash.recentCrashes.value.map { it.id },
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun manualAndAutomaticSentryCrashUploadsUpdateStateWithoutLeakingSetupDetails() {
        val app = activity.get().applicationContext
        val dsn = parseSentryDsn("https://0123456789abcdef@o12345.ingest.de.sentry.io/67890")!!
        val dir = Files.createTempDirectory("app-crash-sentry-test").toFile()
        val uploadedPayloads = CopyOnWriteArrayList<String>()
        var nextResult: SentryUploadResult = SentryUploadResult.Failed("HTTP 500")
        val reporter =
            SentryCrashReporter(
                transport = { _, _, bytes ->
                    uploadedPayloads += bytes.decodeToString()
                    nextResult
                },
                clock = { 1_700_000_050_000L },
            )
        val store = CrashStore(dir, clock = { 1_700_000_010_000L })
        val crashId =
            store.recordJvmCrash(
                threadName = "main",
                throwable = IllegalStateException("manual upload failure"),
                versionName = "0.2.0",
                versionCode = 1430L,
                sdkInt = 37,
                abis = listOf("arm64-v8a"),
                breadcrumbs = BreadcrumbSnapshot(listOf("+0.100s activity.start"), 0L),
                pid = 6101,
            )!!
        val coordinator =
            AppCrashCoordinator(
                appContext = app,
                store = store,
                executor = { it.run() },
                sentryDsn = dsn,
                crashReporter = reporter,
                initialAutoSend = null,
                uploadScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            )
        val f = SavedNavigationFixture(twoTileCollection())
        try {
            // While auto-send preference is still loading, the modal prompt waits instead of
            // flashing on startup.
            assertNull(coordinator.unacknowledgedCrash.value)
            coordinator.onAutoSendPreferenceChanged(false)
            assertEquals(crashId, coordinator.unacknowledgedCrash.value!!.id)

            f.render(crashes = coordinator)
            compose.waitUntil(2_000) { f.desktopShown }
            f.request(DesktopRequest.CrashReport(crashId))
            compose.waitUntil(2_000) {
                compose.onAllNodesWithText("Send crash report").fetchSemanticsNodes().isNotEmpty()
            }

            // Failed and rate-limited uploads surface concise messages and leave retry available.
            compose.onNodeWithText("Send crash report").performClick()
            compose.waitUntil(2_000) {
                compose
                    .onAllNodesWithText("Could not send crash report (HTTP 500)", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            nextResult = SentryUploadResult.RateLimited(60)
            compose.onNodeWithText("Send crash report").performClick()
            compose.waitUntil(2_000) {
                compose
                    .onAllNodesWithText("Retry in 60 s", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            nextResult = SentryUploadResult.RateLimited(null)
            compose.onNodeWithText("Send crash report").performClick()
            compose.waitUntil(2_000) {
                compose
                    .onAllNodesWithText("Retry later", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            // Successful upload marks the report sent and shows Sent in Support's recent list.
            nextResult = SentryUploadResult.Sent
            compose.onNodeWithText("Send crash report").performClick()
            compose.waitUntil(2_000) {
                compose
                    .onAllNodesWithText("Crash report sent to Sentry.")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            assertTrue(crashId in store.sentIds())
            assertTrue(uploadedPayloads.last().contains("manual upload failure"))
            assertTrue(!uploadedPayloads.last().contains("Setup details"))

            // Re-sending an already-sent report returns Sent immediately without a second POST.
            val uploadCountBeforeRepeat = uploadedPayloads.size
            assertEquals(
                SentryUploadResult.Sent,
                runBlocking { coordinator.sendCrashReport(crashId) },
            )
            assertEquals(uploadCountBeforeRepeat, uploadedPayloads.size)

            // Support screen shows the opt-in auto-send toggle and persists it through settings.
            compose.onNodeWithText("Back").performClick()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            f.request(DesktopRequest.Settings)
            compose.onNodeWithText("Diagnostics and bug reports").performScrollTo().performClick()
            compose
                .onNodeWithText("Crash: IllegalStateException", substring = true)
                .performScrollTo()
                .assertIsDisplayed()
            compose
                .onNodeWithText("Automatically send crash reports")
                .performScrollTo()
                .performClick()
            compose.waitUntil(2_000) {
                f.owner.settings.state.value.preferences.autoSendCrashReports
            }

            // Opt-in auto-send uploads a fresh crash silently without popping the launch modal,
            // and disabling auto-send stops further uploads and restores prompts for future ones.
            val autoStore = CrashStore(dir, clock = { 1_700_000_020_000L })
            val autoCrashId =
                autoStore.recordJvmCrash(
                    threadName = "main",
                    throwable = RuntimeException("auto upload crash"),
                    versionName = "0.2.0",
                    versionCode = 1430L,
                    sdkInt = 37,
                    abis = listOf("arm64-v8a"),
                    breadcrumbs = BreadcrumbSnapshot(emptyList(), 0L),
                    pid = 6102,
                )!!
            val autoCoordinator =
                AppCrashCoordinator(
                    appContext = app,
                    store = autoStore,
                    executor = { it.run() },
                    sentryDsn = dsn,
                    crashReporter = reporter,
                    initialAutoSend = null,
                    uploadScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                )
            assertNull(autoCoordinator.unacknowledgedCrash.value)
            autoCoordinator.onAutoSendPreferenceChanged(true)
            assertNull(autoCoordinator.unacknowledgedCrash.value)
            compose.waitUntil(2_000) { autoCrashId in autoStore.sentIds() }
            assertTrue(uploadedPayloads.last().contains("\"report_source\":\"auto\""))
            // Re-notifying with the same value or toggling off and back on when nothing is unsent
            // stays clean without uploading again.
            autoCoordinator.onAutoSendPreferenceChanged(true)
            autoCoordinator.onAutoSendPreferenceChanged(false)
            autoCoordinator.onAutoSendPreferenceChanged(true)
            autoCoordinator.onAutoSendPreferenceChanged(false)

            // Deferred executor covers preference arrival before startup scan completes, and
            // direct send clears a visible unacknowledged prompt immediately.
            val deferredTasks = mutableListOf<Runnable>()
            val directCrashId =
                autoStore.recordJvmCrash(
                    threadName = "main",
                    throwable = RuntimeException("direct send crash"),
                    versionName = "0.2.0",
                    versionCode = 1430L,
                    sdkInt = 37,
                    abis = listOf("arm64-v8a"),
                    breadcrumbs = BreadcrumbSnapshot(emptyList(), 0L),
                    pid = 6105,
                )!!
            val deferredCoordinator =
                AppCrashCoordinator(
                    appContext = app,
                    store = autoStore,
                    executor = { deferredTasks += it },
                    sentryDsn = dsn,
                    crashReporter = reporter,
                    initialAutoSend = null,
                    uploadScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                )
            deferredCoordinator.onAutoSendPreferenceChanged(false)
            // Run preference update before init task to cover !initCompleted early return.
            deferredTasks.removeAt(1).run()
            deferredTasks.removeAt(0).run()
            assertEquals(directCrashId, deferredCoordinator.unacknowledgedCrash.value?.id)
            assertEquals(
                SentryUploadResult.Sent,
                runBlocking { deferredCoordinator.sendCrashReport(directCrashId) },
            )
            assertNull(deferredCoordinator.unacknowledgedCrash.value)
            while (deferredTasks.isNotEmpty()) deferredTasks.removeAt(0).run()

            // Failed auto-send stops the batch without marking the failed crash as sent.
            val failedCrashId =
                autoStore.recordJvmCrash(
                    threadName = "main",
                    throwable = RuntimeException("auto upload failure"),
                    versionName = "0.2.0",
                    versionCode = 1430L,
                    sdkInt = 37,
                    abis = listOf("arm64-v8a"),
                    breadcrumbs = BreadcrumbSnapshot(emptyList(), 0L),
                    pid = 6103,
                )!!
            nextResult = SentryUploadResult.Failed("HTTP 503")
            autoCoordinator.onAutoSendPreferenceChanged(true)
            assertTrue(failedCrashId !in autoStore.sentIds())
            autoCoordinator.onAutoSendPreferenceChanged(false)

            // Missing report ID and unconfigured coordinator fail cleanly without throwing.
            assertTrue(
                runBlocking { autoCoordinator.sendCrashReport("1700000999999-jvm-1.txt") }
                    is SentryUploadResult.Failed,
            )
            val unconfigured = AppCrashCoordinator(app, autoStore, { it.run() })
            assertTrue(
                runBlocking { unconfigured.sendCrashReport(autoCrashId) }
                    is SentryUploadResult.Failed,
            )
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            f.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun navigatingBackMidUploadStillPersistsSentStatusAndRejectsDuplicateSend() {
        val app = activity.get().applicationContext
        val dsn = parseSentryDsn("https://0123456789abcdef@o12345.ingest.de.sentry.io/67890")!!
        val dir = Files.createTempDirectory("app-crash-inflight-test").toFile()
        val store = CrashStore(dir, clock = { 1_700_000_020_000L })
        val crashId =
            store.recordJvmCrash(
                threadName = "main",
                throwable = IllegalStateException("in-flight upload crash"),
                versionName = "0.2.0",
                versionCode = 1430L,
                sdkInt = 37,
                abis = listOf("arm64-v8a"),
                breadcrumbs = BreadcrumbSnapshot(emptyList(), 0L),
                pid = 6104,
            )!!
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val coordinator =
            AppCrashCoordinator(
                appContext = app,
                store = store,
                executor = { it.run() },
                sentryDsn = dsn,
                crashReporter =
                    SentryCrashReporter(
                        transport = { _, _, _ ->
                            started.countDown()
                            assertTrue(release.await(5, TimeUnit.SECONDS))
                            SentryUploadResult.Sent
                        },
                        clock = { 1_700_000_050_000L },
                    ),
                initialAutoSend = false,
                uploadScope = blockingScope,
            )
        val f = SavedNavigationFixture(twoTileCollection())
        try {
            f.render(crashes = coordinator)
            compose.waitUntil(2_000) { f.desktopShown }
            f.request(DesktopRequest.CrashReport(crashId))
            compose.waitUntil(2_000) {
                compose.onAllNodesWithText("Send crash report").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Send crash report").performClick()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            compose.waitUntil(2_000) {
                crashId in coordinator.sendingCrashIds.value &&
                    compose.onAllNodesWithText("Sending…").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(
                SentryUploadResult.Failed("Upload in progress"),
                runBlocking { coordinator.sendCrashReport(crashId) },
            )
            // Navigate Back before releasing the transport; uploadScope still finishes markSent.
            compose.onNodeWithText("Back").performClick()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.desktopShown
            }
            release.countDown()
            compose.waitUntil(5_000) {
                crashId in coordinator.sentCrashIds.value &&
                    crashId !in coordinator.sendingCrashIds.value
            }
            assertTrue(crashId in store.sentIds())
        } finally {
            release.countDown()
            blockingScope.cancel()
            compose.runOnIdle { activity.get().setContent {} }
            f.close()
            dir.deleteRecursively()
        }
    }
}
