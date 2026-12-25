package com.tntmux

import android.app.Application
import android.content.Context
import com.tntmux.core.workspace.CollectionCoordinator
import com.tntmux.core.workspace.WorkspaceCoordinator
import com.tntmux.diagnostics.CrashStore
import com.tntmux.diagnostics.EnergyRecorder
import com.tntmux.diagnostics.SupportDiagnostics
import com.tntmux.diagnostics.installUncaughtExceptionHandler
import com.tntmux.feature.desktop.TileRates
import com.tntmux.ffi.productionCore
import com.tntmux.terminal.termlib.TerminalDiagnostics
import java.io.File
import kotlinx.coroutines.Job

/** What [WorkspaceService] reads of the app's graph. */
internal interface WorkspaceServiceGraph {
    val workspace: WorkspaceCoordinator
    val collection: CollectionCoordinator
    val energy: EnergyRecorder

    /** The tile-rate switch, which the service's dump turns for the desktop. */
    val tileRates: TileRates
}

/** The app's `Application`, which holds the graph that its activity and its service read. */
internal interface AppGraphHost {
    val graph: AppGraph

    /** The part of the graph that [WorkspaceService] reads. */
    val serviceGraph: WorkspaceServiceGraph
}

/** The graph of the app that this context belongs to. */
internal val Context.appGraph: AppGraph
    get() = (applicationContext as AppGraphHost).graph

/**
 * The app's process. Installs the local crash handler and diagnostic hooks in [onCreate] before
 * building its one [AppGraph] at first use under a Job that nothing cancels.
 */
internal class TntmuxApplication : Application(), AppGraphHost {
    private val crashStore: CrashStore by lazy { CrashStore(File(noBackupFilesDir, "crashes")) }

    override fun onCreate() {
        super.onCreate()
        TerminalDiagnostics.logger = SupportDiagnostics
        TerminalDiagnostics.setBreadcrumbs(SupportDiagnostics)
        installUncaughtExceptionHandler(this, crashStore, SupportDiagnostics.ring)
    }

    override val graph: AppGraph by lazy {
        TerminalDiagnostics.logger = SupportDiagnostics
        TerminalDiagnostics.setBreadcrumbs(SupportDiagnostics)
        AppGraph(this, Job(), crashStore) { config -> productionCore(config, SupportDiagnostics) }
    }

    override val serviceGraph: WorkspaceServiceGraph
        get() = graph
}
