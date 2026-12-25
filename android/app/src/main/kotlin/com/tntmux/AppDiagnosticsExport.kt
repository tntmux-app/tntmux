package com.tntmux

import android.content.Context
import androidx.core.content.FileProvider
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.WorkspaceCommands
import com.tntmux.diagnostics.AndroidEnergyPlatform
import com.tntmux.diagnostics.BreadcrumbSnapshot
import com.tntmux.diagnostics.DIAGNOSTIC_SHARE_FILE_THRESHOLD_BYTES
import com.tntmux.diagnostics.DiagnosticEnergySummary
import com.tntmux.diagnostics.DiagnosticEnvironment
import com.tntmux.diagnostics.DiagnosticHostDetail
import com.tntmux.diagnostics.DiagnosticImeDetail
import com.tntmux.diagnostics.DiagnosticSetupDetails
import com.tntmux.diagnostics.DiagnosticTileDetail
import com.tntmux.diagnostics.EnergyRecorder
import com.tntmux.diagnostics.SupportDiagnostics
import com.tntmux.diagnostics.collectDiagnosticEnvironment
import com.tntmux.diagnostics.deleteDiagnosticShareFile
import com.tntmux.diagnostics.exceedsInlineShareLimit
import com.tntmux.diagnostics.formatDiagnosticReport
import com.tntmux.diagnostics.pruneStaleDiagnosticShareFiles
import com.tntmux.diagnostics.readDefaultImePackage
import com.tntmux.diagnostics.writeDiagnosticShareFile
import com.tntmux.feature.hosts.HostsUiState
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Snapshot of Tier 1 diagnostic sections captured once when copying or opening the bug-report
 * preview, so toggling optional Tier 2 setup details keeps the rest of the preview stable.
 */
internal class DiagnosticReportParts(
    private val environment: DiagnosticEnvironment,
    private val energySummary: DiagnosticEnergySummary?,
    private val breadcrumbs: BreadcrumbSnapshot,
    private val warnings: List<String>,
) {
    fun format(setupDetails: DiagnosticSetupDetails?, crashReport: String?): String {
        val diagnosticBody =
            formatDiagnosticReport(
                environment = environment,
                energySummary = energySummary,
                breadcrumbs = breadcrumbs,
                warnings = warnings,
                setupDetails = setupDetails,
            )
        if (crashReport.isNullOrBlank()) return diagnosticBody
        return "${crashReport.trimEnd()}\n\n---\n\n$diagnosticBody"
    }
}

/** Collects Tier 1 diagnostic data off the main thread without reading user setup details. */
internal suspend fun collectDiagnosticReportParts(
    context: Context,
    version: String?,
    collection: WorkspaceCommands,
    energy: EnergyRecorder?,
    isServiceForeground: Boolean,
): DiagnosticReportParts {
    val tileCount = collection.state.value.saved?.tiles?.size ?: 0
    val workspacePhase = collection.connections.value.phase.name.lowercase(Locale.ROOT)
    val appContext = context.applicationContext
    return withContext(Dispatchers.IO) {
        pruneStaleDiagnosticShareFiles(appContext.cacheDir)
        val summary = energy?.diagnosticSummary(isServiceForeground)
        val platformState = AndroidEnergyPlatform(appContext).state()
        val environment =
            collectDiagnosticEnvironment(
                context = appContext,
                versionName = version,
                tileCount = tileCount,
                workspacePhase = workspacePhase,
                platformState = platformState,
            )
        DiagnosticReportParts(
            environment = environment,
            energySummary = summary,
            breadcrumbs = SupportDiagnostics.ring.formatSnapshot(),
            warnings = SupportDiagnostics.warningsSnapshot(),
        )
    }
}

/**
 * Collects opt-in Tier 2 setup metadata (host aliases and ports, session and window names, active
 * programs, and default IME package). Never reads passwords, keys, tokens, clipboard, terminal
 * contents, or keystrokes, and is never persisted.
 */
internal suspend fun collectSetupDetails(
    context: Context,
    hostsState: HostsUiState,
    collection: WorkspaceCommands,
): DiagnosticSetupDetails {
    val hosts =
        (hostsState as? HostsUiState.Ready)?.hosts.orEmpty().map { host ->
            DiagnosticHostDetail(
                alias = host.displayName.ifBlank { "unnamed" },
                port = host.port,
                authFlavor = host.authFlavor.name,
            )
        }
    val tiles =
        collection.state.value.saved?.tiles.orEmpty().map { tile ->
            val controller = collection.controller(tile.id)
            val uiState = controller?.state?.value
            val live =
                when (uiState) {
                    is TerminalUiState.Live -> uiState
                    is TerminalUiState.Reconnecting -> uiState.lastLive
                    is TerminalUiState.Closed -> uiState.stale?.live
                    else -> null
                }
            val paneId = live?.paneId ?: tile.paneId
            val activeProgram = activeTileProgram(controller, paneId)
            val windowId = controller?.frame?.value?.id ?: tile.windowId
            val liveWindowName = windowId?.let { id ->
                controller?.windows?.value?.firstOrNull { it.id == id }?.name
            }
            val resolvedGrid = controller?.frame?.value?.grid ?: tile.grid
            val grid = resolvedGrid?.let { "${it.columns}x${it.rows}" }
            DiagnosticTileDetail(
                sessionName = live?.sessionName ?: tile.sessionName,
                windowName = liveWindowName ?: tile.windowName,
                activeProgram = activeProgram,
                state = diagnosticTileStateLabel(uiState),
                grid = grid,
            )
        }
    val preferences = collection.settings.state.value.preferences
    val appContext = context.applicationContext
    val imePackage = withContext(Dispatchers.IO) { readDefaultImePackage(appContext) }
    return DiagnosticSetupDetails(
        hosts = hosts,
        tiles = tiles,
        ime =
            DiagnosticImeDetail(
                defaultImePackage = imePackage,
                keyboardSuggestions = preferences.keyboardSuggestions,
                keysWithoutKeyboard = preferences.keysWithoutKeyboard,
                recognizePrograms = preferences.recognizePrograms,
            ),
    )
}

internal fun diagnosticTileStateLabel(state: TerminalUiState?): String =
    when (state) {
        null -> "idle"
        TerminalUiState.Attaching -> "attaching"
        is TerminalUiState.TrustPrompt -> "trust-prompt"
        is TerminalUiState.HardFail -> "hard-fail"
        is TerminalUiState.Live -> if (state.paused) "live-paused" else "live"
        is TerminalUiState.Reconnecting -> "reconnecting"
        is TerminalUiState.Closed -> "closed"
        is TerminalUiState.Failed -> "failed"
    }

private fun activeTileProgram(
    controller: com.tntmux.core.workspace.TerminalController?,
    paneId: ULong?,
): String? {
    if (controller == null || paneId == null) return null
    val plugin = controller.programs.plugin(paneId)
    if (plugin != null) return plugin.label
    return controller.programs.panes.value.facts[paneId]?.command
}

/**
 * Shares [report] inline via `ACTION_SEND`, or writes a single transient file in
 * `cacheDir/diagnostics/` off the main thread and attaches it through `FileProvider` when larger
 * than [fileThresholdBytes].
 */
internal suspend fun shareDiagnosticReport(
    context: Context,
    report: String,
    fileThresholdBytes: Int = DIAGNOSTIC_SHARE_FILE_THRESHOLD_BYTES,
) {
    if (!exceedsInlineShareLimit(report, fileThresholdBytes)) {
        SupportDiagnostics.shareReport(context, report)
        return
    }
    val appContext = context.applicationContext
    var writtenFile: File? = null
    val uri =
        try {
            withContext(Dispatchers.IO) {
                val file = writeDiagnosticShareFile(appContext.cacheDir, report)
                writtenFile = file
                FileProvider.getUriForFile(
                    appContext,
                    "${appContext.packageName}.fileprovider",
                    file,
                )
            }
        } catch (cancelled: CancellationException) {
            writtenFile?.let { file ->
                withContext(NonCancellable + Dispatchers.IO) { deleteDiagnosticShareFile(file) }
            }
            throw cancelled
        } catch (_: Exception) {
            writtenFile?.let { file ->
                withContext(NonCancellable + Dispatchers.IO) { deleteDiagnosticShareFile(file) }
            }
            SupportDiagnostics.showShareFailed(context)
            return
        }
    SupportDiagnostics.shareReport(context, report, uri)
}
