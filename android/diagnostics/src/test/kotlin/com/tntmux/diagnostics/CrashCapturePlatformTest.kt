package com.tntmux.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ContextWrapper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowActivityManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@LooperMode(LooperMode.Mode.PAUSED)
class CrashCapturePlatformTest {
    @Test
    fun capturesCrashNativeTombstoneAndAnrHistoricalExitsBehindApiGates() {
        val app = RuntimeEnvironment.getApplication()
        val am = app.getSystemService(ActivityManager::class.java)
        val shadowAm = shadowOf(am)

        // Build a minimal protobuf tombstone (arch=ARM64, signal=SIGABRT).
        val tombstoneBytes =
            ByteArrayOutputStream()
                .apply {
                    write(byteArrayOf(0x08, 0x01)) // field 1 varint = 1 (arm64)
                    val sig = byteArrayOf(0x08, 0x06, 0x12, 0x07) + "SIGABRT".toByteArray()
                    write(0x52) // field 10 length-delimited
                    write(sig.size)
                    write(sig)
                }
                .toByteArray()

        shadowAm.addApplicationExitInfo(
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setProcessName(app.packageName)
                .setPid(101)
                .setReason(ApplicationExitInfo.REASON_LOW_MEMORY)
                .setTimestamp(1_700_000_001_000L)
                .build(),
        )
        shadowAm.addApplicationExitInfo(
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setProcessName(app.packageName)
                .setPid(102)
                .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
                .setStatus(6)
                .setImportance(100)
                .setDescription("native abort")
                .setProcessStateSummary("v=1 fg=1 p=active t=2 b=3".toByteArray())
                .setTraceInputStream(ByteArrayInputStream(tombstoneBytes))
                .setTimestamp(1_700_000_002_000L)
                .build(),
        )
        shadowAm.addApplicationExitInfo(
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setProcessName(app.packageName)
                .setPid(103)
                .setReason(ApplicationExitInfo.REASON_ANR)
                .setImportance(100)
                .setDescription("Input dispatching timed out")
                .setTraceInputStream(
                    ByteArrayInputStream("\"main\" prio=5 Blocked\n".toByteArray()),
                )
                .setTimestamp(1_700_000_003_000L)
                .build(),
        )
        shadowAm.addApplicationExitInfo(
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setProcessName(app.packageName)
                .setPid(104)
                .setReason(ApplicationExitInfo.REASON_CRASH)
                .setImportance(100)
                .setDescription("NullPointerException")
                .setTraceInputStream(ByteArrayInputStream("at com.tntmux.Main.run\n".toByteArray()))
                .setTimestamp(1_700_000_004_000L)
                .build(),
        )

        val dir = Files.createTempDirectory("crash-platform-test").toFile()
        try {
            val store = CrashStore(dir)
            // Pre-API 30 is a clean no-op.
            assertFalse(captureHistoricalCrashes(app, store, sdkInt = 29))
            assertTrue(store.listSummaries().isEmpty())

            // API 37 captures crash + native + ANR and ignores low-memory.
            assertTrue(captureHistoricalCrashes(app, store, sdkInt = 37))
            val summaries = store.listSummaries()
            assertEquals(listOf("crash", "anr", "native"), summaries.map { it.kind })
            val nativeReport = store.readReport(summaries[2].id)!!
            assertTrue(nativeReport.contains("ABI: arm64"))
            assertTrue(nativeReport.contains("Signal: SIGABRT (6)"))
            assertTrue(nativeReport.contains("Process state: v=1 fg=1 p=active t=2 b=3"))
            val anrReport = store.readReport(summaries[1].id)!!
            assertTrue(anrReport.contains("\"main\" prio=5 Blocked"))
            val crashReport = store.readReport(summaries[0].id)!!
            assertTrue(crashReport.contains("at com.tntmux.Main.run"))

            // Subsequent scan is idempotent via watermark.
            assertFalse(captureHistoricalCrashes(app, store, sdkInt = 37))

            // Process state summary updates safely on API 30+ (clamping over 128 B) and no-ops
            // below API 30.
            updateProcessStateSummary(app, "v=1 fg=1 p=active t=1 b=0".toByteArray(), sdkInt = 29)
            updateProcessStateSummary(app, ByteArray(200) { 'a'.code.toByte() }, sdkInt = 37)

            // API 30 captures native exit metadata without calling API 31 tombstone parsing.
            val dir30 = Files.createTempDirectory("crash-platform-30").toFile()
            try {
                val store30 = CrashStore(dir30)
                assertTrue(captureHistoricalCrashes(app, store30, sdkInt = 30))
                val native30 = store30.listSummaries().first { it.kind == "native" }
                assertFalse(store30.readReport(native30.id)!!.contains("ABI:"))
            } finally {
                dir30.deleteRecursively()
            }

            // Null/corrupt traces, duplicate records, and older out-of-order timestamps are
            // handled.
            shadowAm.addApplicationExitInfo(
                ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                    .setProcessName(app.packageName)
                    .setPid(105)
                    .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
                    .setStatus(11)
                    .setDescription("native without trace")
                    .setTimestamp(1_700_000_006_000L)
                    .build(),
            )
            shadowAm.addApplicationExitInfo(
                ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                    .setProcessName(app.packageName)
                    .setPid(106)
                    .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
                    .setStatus(11)
                    .setDescription("native corrupt trace")
                    .setTraceInputStream(ByteArrayInputStream(byteArrayOf(0x00, 0x00)))
                    .setTimestamp(1_700_000_005_000L)
                    .build(),
            )
            shadowAm.addApplicationExitInfo(
                ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                    .setProcessName(app.packageName)
                    .setPid(107)
                    .setReason(ApplicationExitInfo.REASON_ANR)
                    .setDescription("anr without trace")
                    .setTimestamp(1_700_000_005_500L)
                    .build(),
            )
            assertTrue(captureHistoricalCrashes(app, store, sdkInt = 37))
            assertEquals(1_700_000_006_000L, store.readExitWatermark())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun ignoresHistoricalExitsBeforePackageLastUpdateTimeAndAdvancesWatermark() {
        val app = RuntimeEnvironment.getApplication()
        val am = app.getSystemService(ActivityManager::class.java)
        val shadowAm = shadowOf(am)
        val upgradeTime = 1_700_000_010_000L

        shadowAm.addApplicationExitInfo(
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setProcessName(app.packageName)
                .setPid(201)
                .setReason(ApplicationExitInfo.REASON_CRASH)
                .setDescription("Pre-upgrade crash")
                .setTimestamp(upgradeTime - 5_000L)
                .build(),
        )
        shadowAm.addApplicationExitInfo(
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setProcessName(app.packageName)
                .setPid(202)
                .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
                .setStatus(11)
                .setDescription("Pre-upgrade native crash")
                .setTimestamp(upgradeTime - 2_000L)
                .build(),
        )
        shadowAm.addApplicationExitInfo(
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setProcessName(app.packageName)
                .setPid(203)
                .setReason(ApplicationExitInfo.REASON_PACKAGE_UPDATED)
                .setTimestamp(upgradeTime)
                .build(),
        )

        val dir = Files.createTempDirectory("crash-upgrade-filter").toFile()
        try {
            @Suppress("DEPRECATION") val pkg = app.packageManager.getPackageInfo(app.packageName, 0)
            pkg.lastUpdateTime = upgradeTime
            shadowOf(app.packageManager).installPackage(pkg)
            assertEquals(upgradeTime, readPackageLastUpdateTime(app))
            val missingPkgContext =
                object : ContextWrapper(app) {
                    override fun getPackageName(): String = "com.tntmux.missing.package"
                }
            assertEquals(0L, readPackageLastUpdateTime(missingPkgContext))

            val store = CrashStore(dir)
            // First scan after upgrading uses PackageInfo.lastUpdateTime, ignores pre-upgrade
            // crashes, and advances the watermark.
            assertFalse(captureHistoricalCrashes(app, store, sdkInt = 37))
            assertTrue(store.listSummaries().isEmpty())
            assertEquals(upgradeTime, store.readExitWatermark())
            // Rescanning is idempotent once the watermark passes pre-upgrade exits.
            assertFalse(captureHistoricalCrashes(app, store, sdkInt = 37))

            // Crashes at or after the upgrade are captured normally.
            shadowAm.addApplicationExitInfo(
                ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                    .setProcessName(app.packageName)
                    .setPid(204)
                    .setReason(ApplicationExitInfo.REASON_CRASH)
                    .setDescription("Post-upgrade crash")
                    .setTimestamp(upgradeTime + 5_000L)
                    .build(),
            )
            assertTrue(captureHistoricalCrashes(app, store, sdkInt = 37))
            val summaries = store.listSummaries()
            assertEquals(1, summaries.size)
            assertEquals("Post-upgrade crash", summaries[0].title)
            assertEquals(upgradeTime + 5_000L, store.readExitWatermark())
        } finally {
            dir.deleteRecursively()
        }
    }
}
