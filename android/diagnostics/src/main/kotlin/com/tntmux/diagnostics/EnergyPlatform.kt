package com.tntmux.diagnostics

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.usage.UsageStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * Android's side of [EnergyPlatform]; [sdkInt] is injectable so both sides of every gate are
 * tested.
 */
class AndroidEnergyPlatform(
    private val context: Context,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val proc: File = File("/proc/self"),
) : EnergyPlatform {
    override val tickMs: Long = clockTickMs(read { Os.sysconf(OsConstants._SC_CLK_TCK) })

    /** System services always exist on a device; a failure only loses that one reading. */
    private inline fun <reified T : Any> service(): T = context.getSystemService(T::class.java)!!

    private fun <T> read(block: () -> T): T? = runCatching(block).getOrNull()

    // The injected sdkInt gates every newer call; lint cannot see through it.
    @SuppressLint("NewApi")
    override fun state(): PlatformState =
        PlatformState(
            sdk = sdkInt,
            standbyBucket =
                if (sdkInt >= 28) read { service<UsageStatsManager>().appStandbyBucket } else null,
            backgroundRestricted =
                if (sdkInt >= 28) read { service<ActivityManager>().isBackgroundRestricted }
                else null,
            batteryOptimizationExempt =
                read {
                    service<PowerManager>().isIgnoringBatteryOptimizations(context.packageName)
                },
            vpn =
                read {
                    service<ConnectivityManager>().let {
                        transportsOf(it, it.activeNetwork).contains("vpn")
                    }
                },
        )

    override fun cpu(): CpuSample? = readCpu(proc)

    @SuppressLint("NewApi")
    override fun exitsAfter(watermark: Long): List<ExitEntry> {
        if (sdkInt < 30) return emptyList()
        val exits = read {
            service<ActivityManager>()
                .getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXITS)
        }
        return exits
            .orEmpty()
            .filter { it.timestamp > watermark }
            .sortedBy { it.timestamp }
            .map {
                ExitEntry(
                    it.timestamp,
                    it.pid,
                    exitReason(it.reason),
                    it.importance,
                    it.pss,
                    it.rss,
                )
            }
    }
}

/** ApplicationExitInfo reason codes as names. */
fun exitReason(reason: Int): String =
    when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "exit-self"
        ApplicationExitInfo.REASON_SIGNALED -> "signaled"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low-memory"
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash-native"
        ApplicationExitInfo.REASON_ANR -> "anr"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization-failure"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission-change"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive-resource-usage"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "user-requested"
        ApplicationExitInfo.REASON_USER_STOPPED -> "user-stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency-died"
        ApplicationExitInfo.REASON_OTHER -> "other"
        ApplicationExitInfo.REASON_FREEZER -> "freezer"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "package-state-change"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "package-updated"
        else -> "unknown-$reason"
    }

/** A validated, non-VPN Internet network: one Android may route app traffic through. */
fun physicalInternet(capabilities: NetworkCapabilities?): Boolean =
    capabilities != null && PHYSICAL_CAPABILITIES.all { capabilities.hasCapability(it) }

val PHYSICAL_CAPABILITIES =
    listOf(
        NetworkCapabilities.NET_CAPABILITY_INTERNET,
        NetworkCapabilities.NET_CAPABILITY_NOT_VPN,
        NetworkCapabilities.NET_CAPABILITY_VALIDATED,
    )

/** A network's transports as sorted names joined with `+`, such as `vpn+wifi`. */
fun transportsOf(manager: ConnectivityManager, network: Network?): String {
    val capabilities = network?.let { manager.getNetworkCapabilities(it) } ?: return "none"
    return listOf(
            NetworkCapabilities.TRANSPORT_WIFI to "wifi",
            NetworkCapabilities.TRANSPORT_CELLULAR to "cellular",
            NetworkCapabilities.TRANSPORT_ETHERNET to "ethernet",
            NetworkCapabilities.TRANSPORT_BLUETOOTH to "bluetooth",
            NetworkCapabilities.TRANSPORT_VPN to "vpn",
        )
        .filter { capabilities.hasTransport(it.first) }
        .map { it.second }
        .sorted()
        .joinToString("+")
        .ifEmpty { "other" }
}
