package com.tntmux

import android.content.Context
import android.os.Build
import com.tntmux.diagnostics.CrashStore
import com.tntmux.diagnostics.CrashSummary
import com.tntmux.diagnostics.SentryCrashReporter
import com.tntmux.diagnostics.SentryDsn
import com.tntmux.diagnostics.SentryUploadResult
import com.tntmux.diagnostics.SupportDiagnostics
import com.tntmux.diagnostics.captureHistoricalCrashes
import com.tntmux.diagnostics.collectDiagnosticEnvironment
import com.tntmux.diagnostics.formatProcessStateSummary
import com.tntmux.diagnostics.readPackageLastUpdateTime
import com.tntmux.diagnostics.updateProcessStateSummary
import com.tntmux.feature.settings.RecentCrashItem
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val CRASH_TIME_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

/**
 * Coordinates on-device crash capture on the existing `tntmux-energy` background executor and
 * optional zero-SDK Sentry uploads on [uploadScope]. Scans historical `ApplicationExitInfo` crashes
 * on startup, tracks recent and sent crash summaries, reads stored crash files off the main thread,
 * and writes bounded process state summaries on lifecycle edges.
 */
class AppCrashCoordinator(
    private val appContext: Context,
    private val store: CrashStore,
    private val executor: Executor,
    private val sentryDsn: SentryDsn? = null,
    private val crashReporter: SentryCrashReporter = SentryCrashReporter(),
    initialAutoSend: Boolean? = false,
    private val uploadScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    /** Whether this build has a validated Sentry DSN configured for crash uploads. */
    val canSendCrashReports: Boolean
        get() = sentryDsn != null

    private val mutableUnacknowledged = MutableStateFlow<CrashSummary?>(null)
    val unacknowledgedCrash: StateFlow<CrashSummary?> = mutableUnacknowledged

    private val mutableRecent = MutableStateFlow<List<CrashSummary>>(emptyList())
    val recentCrashes: StateFlow<List<CrashSummary>> = mutableRecent

    private val mutableSent = MutableStateFlow<Set<String>>(emptySet())
    val sentCrashIds: StateFlow<Set<String>> = mutableSent

    private val mutableSending = MutableStateFlow<Set<String>>(emptySet())
    val sendingCrashIds: StateFlow<Set<String>> = mutableSending

    private var foreground = false
    @Volatile private var workspacePhase = "idle"
    @Volatile private var tileCount = 0
    private var cachedVersionCode: Long? = null
    private var cachedLastUpdateTimeMs: Long? = null
    @Volatile private var autoSendEnabled: Boolean? = initialAutoSend
    private var pendingUnacknowledged: CrashSummary? = null
    private var initCompleted = false
    private var autoSendJob: Job? = null
    private val inFlightSends = Collections.synchronizedSet(HashSet<String>())

    init {
        executor.execute {
            val lastUpdate = resolveLastUpdateTimeMs()
            runCatching { store.pruneOrphanedTempFiles() }
            runCatching {
                captureHistoricalCrashes(appContext, store, lastUpdateTimeMs = lastUpdate)
            }
            initCompleted = true
            runCatching { refreshSummaries(lastUpdate) }
            maybeStartAutoSend(lastUpdate)
        }
    }

    /** Updates the persisted opt-in auto-send preference once workspace settings load or change. */
    fun onAutoSendPreferenceChanged(enabled: Boolean) {
        executor.execute {
            if (autoSendEnabled == enabled) return@execute
            autoSendEnabled = enabled
            if (!enabled) {
                autoSendJob?.cancel()
                autoSendJob = null
            }
            if (!initCompleted) return@execute
            val lastUpdate = resolveLastUpdateTimeMs()
            publishUnacknowledged()
            maybeStartAutoSend(lastUpdate)
        }
    }

    /** Marks [id] acknowledged and updates the pending prompt state immediately. */
    fun acknowledge(id: String) {
        if (mutableUnacknowledged.value?.id == id) {
            mutableUnacknowledged.value = null
        }
        executor.execute {
            runCatching {
                store.acknowledge(id)
                refreshSummaries(resolveLastUpdateTimeMs())
            }
        }
    }

    /** Reads the stored crash report for [id] off the main thread. */
    suspend fun readReport(id: String): String? =
        withContext(Dispatchers.IO) { store.readReport(id) }

    /**
     * Uploads the stored Tier 1 crash report for [id] to Sentry on [uploadScope] so navigating away
     * never drops persistence of a completed upload. Never includes Tier 2 setup details.
     */
    suspend fun sendCrashReport(id: String, automatic: Boolean = false): SentryUploadResult {
        val dsn = sentryDsn ?: return SentryUploadResult.Failed("Not configured")
        if (id in mutableSent.value) return SentryUploadResult.Sent
        if (!inFlightSends.add(id)) return SentryUploadResult.Failed("Upload in progress")
        mutableSending.update { it + id }
        val deferred = uploadScope.async {
            try {
                val reportText =
                    store.readReport(id)
                        ?: return@async SentryUploadResult.Failed("Crash report missing")
                val env =
                    collectDiagnosticEnvironment(
                        context = appContext,
                        versionName = null,
                        tileCount = tileCount,
                        workspacePhase = workspacePhase,
                        platformState = null,
                    )
                val result =
                    crashReporter.send(
                        dsn = dsn,
                        crashId = id,
                        crashReportText = reportText,
                        environment = env,
                        automatic = automatic,
                    )
                if (result is SentryUploadResult.Sent) {
                    runCatching {
                        store.markSent(id)
                        store.acknowledge(id)
                    }
                    mutableSent.update { it + id }
                    if (mutableUnacknowledged.value?.id == id) {
                        mutableUnacknowledged.value = null
                    }
                    executor.execute {
                        runCatching { refreshSummaries(resolveLastUpdateTimeMs()) }
                    }
                }
                result
            } finally {
                inFlightSends.remove(id)
                mutableSending.update { it - id }
            }
        }
        return deferred.await()
    }

    /** Updates Android's API 30+ process state summary on Activity foreground/background edges. */
    fun onForegroundChanged(isForeground: Boolean) {
        executor.execute {
            if (foreground == isForeground) return@execute
            foreground = isForeground
            publishProcessState()
        }
    }

    /** Updates Android's API 30+ process state summary on workspace phase or tile-count edges. */
    fun onWorkspaceStateChanged(phase: String, tiles: Int) {
        executor.execute {
            if (workspacePhase == phase && tileCount == tiles) return@execute
            workspacePhase = phase
            tileCount = tiles
            publishProcessState()
        }
    }

    private fun resolveLastUpdateTimeMs(): Long =
        cachedLastUpdateTimeMs
            ?: readPackageLastUpdateTime(appContext).also { cachedLastUpdateTimeMs = it }

    private fun refreshSummaries(minPromptTimestampMs: Long) {
        mutableRecent.value = store.listSummaries()
        mutableSent.value = store.sentIds()
        pendingUnacknowledged = store.latestUnacknowledged(minPromptTimestampMs)
        publishUnacknowledged()
    }

    private fun publishUnacknowledged() {
        val suppressPrompt = sentryDsn != null && autoSendEnabled != false
        mutableUnacknowledged.value = if (suppressPrompt) null else pendingUnacknowledged
    }

    private fun maybeStartAutoSend(minTimestampMs: Long) {
        if (sentryDsn == null || autoSendEnabled != true) return
        val unsent = runCatching { store.unsentAfter(minTimestampMs) }.getOrDefault(emptyList())
        if (unsent.isEmpty()) return
        autoSendJob = uploadScope.launch {
            for (summary in unsent) {
                if (autoSendEnabled != true) break
                if (summary.id in inFlightSends) continue
                val result = sendCrashReport(summary.id, automatic = true)
                if (result !is SentryUploadResult.Sent) break
            }
        }
    }

    private fun publishProcessState() {
        val versionCode =
            cachedVersionCode
                ?: readAppVersionCode(appContext).also {
                    cachedVersionCode = it
                }
        val summary =
            formatProcessStateSummary(
                versionCode = versionCode,
                foreground = foreground,
                phase = workspacePhase,
                tileCount = tileCount,
                lastBreadcrumbCode = SupportDiagnostics.ring.lastCode(),
            )
        updateProcessStateSummary(appContext, summary)
    }

    @Suppress("DEPRECATION")
    private fun readAppVersionCode(context: Context): Long = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else info.versionCode.toLong()
    }
        .getOrDefault(0L)
}

internal fun CrashSummary.toRecentCrashItem(
    zoneId: ZoneId = ZoneId.systemDefault(),
    sent: Boolean = false,
): RecentCrashItem {
    val kindLabel =
        when (kind) {
            "jvm" -> "Crash"
            "native" -> "Native crash"
            "anr" -> "ANR"
            else -> "Crash"
        }
    val formattedTime = runCatching {
        Instant.ofEpochMilli(timestampMs).atZone(zoneId).format(CRASH_TIME_FORMAT)
    }
        .getOrDefault("")
    val label = if (title.equals(kindLabel, ignoreCase = true)) title else "$kindLabel: $title"
    return RecentCrashItem(
        id = id,
        label = label,
        detail = formattedTime.ifEmpty { kind },
        sent = sent,
    )
}
