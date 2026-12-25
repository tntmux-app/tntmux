package com.tntmux.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@LooperMode(LooperMode.Mode.PAUSED)
class AndroidEnergyPlatformTest {
    @Test
    fun androidEnergyPlatformReadsStateCpuAndExitsBehindApiGates() {
        val app = RuntimeEnvironment.getApplication()
        val activity = app.getSystemService(android.app.ActivityManager::class.java)
        shadowOf(app.getSystemService(android.app.usage.UsageStatsManager::class.java))
            .setCurrentAppStandbyBucket(android.app.usage.UsageStatsManager.STANDBY_BUCKET_RARE)
        shadowOf(activity).setBackgroundRestricted(true)
        shadowOf(app.getSystemService(android.os.PowerManager::class.java))
            .setIgnoringBatteryOptimizations(app.packageName, true)
        for ((timestamp, reason) in
            listOf(
                500L to android.app.ApplicationExitInfo.REASON_LOW_MEMORY,
                900L to android.app.ApplicationExitInfo.REASON_CRASH,
            )) {
            shadowOf(activity)
                .addApplicationExitInfo(
                    org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder
                        .newBuilder()
                        .setProcessName(app.packageName)
                        .setPid(timestamp.toInt())
                        .setReason(reason)
                        .setImportance(125)
                        .setPss(4_000)
                        .setRss(9_000)
                        .setTimestamp(timestamp)
                        .build(),
                )
        }
        val proc = java.nio.file.Files.createTempDirectory("proc").toFile()
        try {
            java.io
                .File(proc, "stat")
                .writeText("100 (com.tntmux) S 1 2 3 4 5 6 7 8 9 10 30 20 0 0\n")
            val current = AndroidEnergyPlatform(app, 37, proc)
            val state = current.state()
            assertEquals(37, state.sdk)
            assertEquals(
                android.app.usage.UsageStatsManager.STANDBY_BUCKET_RARE,
                state.standbyBucket,
            )
            assertEquals(true, state.backgroundRestricted)
            assertEquals(true, state.batteryOptimizationExempt)
            assertNotNull(state.vpn)
            assertEquals(listOf("low-memory", "crash"), current.exitsAfter(0).map { it.reason })
            assertEquals(
                ExitEntry(900, 900, "crash", 125, 4_000, 9_000),
                current.exitsAfter(500).single(),
            )
            assertEquals(50L, current.cpu()!!.processTicks)
            assertTrue(current.tickMs > 0)
            val old = AndroidEnergyPlatform(app, 26, proc)
            assertNull(old.state().standbyBucket)
            assertNull(old.state().backgroundRestricted)
            assertTrue(old.exitsAfter(0).isEmpty())
        } finally {
            proc.deleteRecursively()
        }
        val reasons =
            listOf(
                android.app.ApplicationExitInfo.REASON_EXIT_SELF,
                android.app.ApplicationExitInfo.REASON_SIGNALED,
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY,
                android.app.ApplicationExitInfo.REASON_CRASH,
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE,
                android.app.ApplicationExitInfo.REASON_ANR,
                android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
                android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE,
                android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
                android.app.ApplicationExitInfo.REASON_USER_REQUESTED,
                android.app.ApplicationExitInfo.REASON_USER_STOPPED,
                android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED,
                android.app.ApplicationExitInfo.REASON_OTHER,
                android.app.ApplicationExitInfo.REASON_FREEZER,
                android.app.ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE,
                android.app.ApplicationExitInfo.REASON_PACKAGE_UPDATED,
                999,
            )
        assertEquals(
            listOf(
                "exit-self",
                "signaled",
                "low-memory",
                "crash",
                "crash-native",
                "anr",
                "initialization-failure",
                "permission-change",
                "excessive-resource-usage",
                "user-requested",
                "user-stopped",
                "dependency-died",
                "other",
                "freezer",
                "package-state-change",
                "package-updated",
                "unknown-999",
            ),
            reasons.map { exitReason(it) },
        )
    }
}
