package com.tntmux

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Resources
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.tntmux.core.workspace.BenchAction
import com.tntmux.core.workspace.BenchCommand
import com.tntmux.core.workspace.BenchCommands
import com.tntmux.core.workspace.WorkspaceCoordinator
import com.tntmux.core.workspace.WorkspacePhase
import com.tntmux.core.workspace.WorkspaceState
import com.tntmux.core.workspace.benchOutcome
import com.tntmux.core.workspace.run
import com.tntmux.diagnostics.BreadcrumbCode
import com.tntmux.diagnostics.SupportDiagnostics
import java.io.FileDescriptor
import java.io.PrintWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

internal fun Resources.workspaceNotificationText(state: WorkspaceState): String =
    when (state.phase) {
        WorkspacePhase.STOPPING -> getString(R.string.app_workspace_disconnecting)
        WorkspacePhase.FAILED -> getString(R.string.app_workspace_cleanup_failed)
        else ->
            getQuantityString(
                R.plurals.app_workspace_sessions,
                state.sessions.size,
                state.sessions.size,
            )
    }

/** Started (not Activity-bound): removing the UI does not remove its owner. */
class WorkspaceService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var workspace: WorkspaceCoordinator
    private lateinit var notifications: NotificationManager
    private var ownedEpoch = -1L
    private var lastStartId = 0
    private var awaitingStart = true
    private var restoring = false
    private var restoration: Job? = null
    private var foregroundOwner: WorkspaceCoordinator.ForegroundOwner? = null
    private var benchRequests = 0
    private var benchStatus = "none\n"
    private var benchFailures = 0
    private var benchJob: Job? = null

    private val isCurrentOwner: Boolean
        get() = foregroundOwner?.isCurrent == true

    override fun onCreate() {
        super.onCreate()
        workspace = graph.workspace
        notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                getString(R.string.app_workspace_channel),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        scope.launch {
            workspace.state.collect { state ->
                if (state.phase == WorkspacePhase.IDLE) {
                    if (!awaitingStart && !restoring) stopIdle()
                } else if (isCurrentOwner) {
                    notifications.notify(NOTIFICATION_ID, notification(state))
                }
            }
        }
        // Android drops a post made while notifications are off and never shows it later, so
        // turning them on posts it
        // again: the activity says so when it resumes, and Android's broadcast when they're turned
        // on in its
        // settings with the app in the background.
        workspace.notificationsAllowed
            .onEach { allowed ->
                val state = workspace.state.value
                if (allowed && state.phase != WorkspacePhase.IDLE && isCurrentOwner) {
                    notifications.notify(NOTIFICATION_ID, notification(state))
                }
            }
            .launchIn(scope)
        ContextCompat.registerReceiver(
            this,
            accessChanged,
            IntentFilter(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private val accessChanged =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                workspace.notificationAccess(
                    getSystemService(NotificationManager::class.java).areNotificationsEnabled(),
                )
            }
        }

    private val graph: WorkspaceServiceGraph
        get() = (application as AppGraphHost).serviceGraph

    private fun stopIdle() {
        SupportDiagnostics.ring.record(BreadcrumbCode.SERVICE_STOP_IDLE)
        foregroundOwner?.close()
        foregroundOwner = null
        if (workspace.hasForegroundOwner) {
            stopForeground(STOP_FOREGROUND_DETACH)
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            notifications.cancel(NOTIFICATION_ID)
        }
        stopSelf(lastStartId)
    }

    private fun acknowledge(epoch: Long) {
        if (workspace.serviceStarted(epoch)) ownedEpoch = epoch
    }

    private fun promoteOwner() {
        promote(workspace.state.value)
        if (foregroundOwner == null) foregroundOwner = workspace.bindForegroundOwner(::acknowledge)
        if (workspace.state.value.phase != WorkspacePhase.IDLE)
            ownedEpoch = workspace.state.value.epoch
    }

    private fun restore() {
        if (restoring) return
        restoring = true
        SupportDiagnostics.ring.record(BreadcrumbCode.SERVICE_RESTORE_START)
        try {
            promoteOwner() // No disk, credential, or SSH work before this boundary.
        } catch (_: RuntimeException) {
            restoring = false
            stopIdle()
            return
        }
        restoration =
            scope
                .launch(start = CoroutineStart.LAZY) {
                    val collection = graph.collection
                    val pending = collection.restoreFromService()
                    try {
                        pending.join()
                    } finally {
                        collection.cancelServiceRestoration(pending)
                        restoring = false
                        graph.energy.backgroundRestore(restoredPhase(workspace.state.value.phase))
                        if (workspace.state.value.phase == WorkspacePhase.IDLE) stopIdle()
                    }
                }
                .also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        awaitingStart = false
        val priorProcess = intent?.getStringExtra(EXTRA_PROCESS)?.let { it != processId } == true
        graph.energy.serviceStart(serviceStartCause(intent?.action, intent == null, priorProcess))
        when {
            intent?.action == ACTION_EXIT -> {
                graph.collection.exit()
                restoration?.cancel()
                return START_NOT_STICKY
            }
            intent == null || intent.action == ACTION_START -> {
                val current = workspace.state.value
                val restart = intent == null || priorProcess
                val epoch = if (restart) current.epoch else intent!!.getLongExtra(EXTRA_EPOCH, -1)
                if (
                    restart &&
                        (current.phase == WorkspacePhase.IDLE ||
                            (current.phase == WorkspacePhase.STOPPING &&
                                !graph.collection.state.value.exiting))
                )
                    restore()
                else if (current.phase == WorkspacePhase.IDLE) stopIdle()
                else {
                    try {
                        // Exit can invalidate a queued start before Android
                        // delivers it. Still satisfy foreground promotion while
                        // cleanup is pending/failed, without opening stale SSH.
                        promoteOwner()
                        acknowledge(epoch)
                    } catch (_: RuntimeException) {
                        workspace.serviceStartFailed(epoch)
                        stopSelf(startId)
                        return START_NOT_STICKY
                    }
                }
            }
            else -> {
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        return if (
            restoring ||
                workspace.state.value.phase == WorkspacePhase.STARTING ||
                workspace.state.value.phase == WorkspacePhase.RUNNING
        )
            START_STICKY
        else START_NOT_STICKY
    }

    private fun promote(state: WorkspaceState) {
        val notification = notification(state)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * `dumpsys activity service …WorkspaceService [--json | --reset TOKEN]`: the energy readout;
     * `--tile-rates on|off` switches the graph's [WorkspaceServiceGraph.tileRates]; `--bench …`
     * runs the benchmark suite's [BenchCommands] (main thread, like every service callback).
     */
    override fun dump(fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        val list = args.orEmpty().toList()
        val reply =
            graph.tileRates.command(list) {
                graph.collection.settings.state.value.run { preferences.takeIf { loaded } }
            } ?: bench(list)
        if (reply != null) writer.print(reply).also { writer.flush() }
        else graph.energy.dump(writer, list, foregroundOwner != null)
    }

    /**
     * Tiles and status reply at once; actions queue in order on the main thread, since a dump can't
     * wait for a save. `--bench status` reports the latest action and counts failures, so an action
     * nobody waited for can't fail unseen.
     */
    private fun bench(args: List<String>): String? {
        val command =
            try {
                BenchCommands.parse(args)
            } catch (error: IllegalArgumentException) {
                return BenchCommands.usage(error)
            }
        return when (command) {
            null -> null
            BenchCommand.Tiles -> BenchCommands.tiles(graph.collection)
            BenchCommand.Status ->
                BenchCommands.status(
                    benchStatus,
                    benchFailures,
                    graph.collection.settings.state.value.run { preferences.takeIf { loaded } },
                )
            is BenchAction -> {
                val collection = graph.collection
                val id = ++benchRequests
                benchStatus = "running $id\n"
                val previous = benchJob
                benchJob = scope.launch {
                    previous?.join()
                    val outcome =
                        benchOutcome(id, { collection.state.value.error }) {
                            command.run(collection)
                        }
                    if (outcome.startsWith("failed")) benchFailures++
                    // A later action stays "running" until it finishes.
                    if (id == benchRequests) benchStatus = outcome
                }
                "queued $id\n"
            }
        }
    }

    override fun onDestroy() {
        val currentOwner = isCurrentOwner
        foregroundOwner?.close()
        foregroundOwner = null
        restoration?.cancel()
        // Cancel collectors before tearing down the workspace so a synchronous STOPPING update
        // cannot re-post an un-owned notification during destruction.
        scope.cancel()
        if (currentOwner) workspace.serviceDestroyed(ownedEpoch)
        if (!workspace.hasForegroundOwner) notifications.cancel(NOTIFICATION_ID)
        unregisterReceiver(accessChanged)
        super.onDestroy()
    }

    private fun notification(state: WorkspaceState): Notification {
        val open =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java)
                    .setAction(ACTION_OPEN)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP,
                    ),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val exit =
            PendingIntent.getService(
                this,
                1,
                Intent(this, WorkspaceService::class.java).setAction(ACTION_EXIT),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_tntmux)
            .setContentTitle(getString(R.string.app_workspace_title))
            .setContentText(
                if (restoring && state.phase == WorkspacePhase.IDLE)
                    getString(R.string.app_workspace_restoring)
                else resources.workspaceNotificationText(state),
            )
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(null, getString(R.string.app_workspace_exit), exit)
                    .build(),
            )
            .build()
    }

    companion object {
        const val ACTION_OPEN = "com.tntmux.OPEN_WORKSPACE"
        internal const val ACTION_START = "com.tntmux.START_WORKSPACE"
        internal const val ACTION_EXIT = "com.tntmux.EXIT_WORKSPACE"
        internal const val EXTRA_EPOCH = "workspace_epoch"
        internal const val EXTRA_PROCESS = "workspace_process"
        private val processId = java.util.UUID.randomUUID().toString()
        internal const val NOTIFICATION_ID = 1
        private const val CHANNEL = "ssh_workspace"

        fun start(context: Context, epoch: Long) {
            context.startForegroundService(
                Intent(context, WorkspaceService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_EPOCH, epoch)
                    .putExtra(EXTRA_PROCESS, processId),
            )
        }
    }
}

/**
 * A restore brought tiles back (Exit cancelling it leaves the workspace stopping, not restored).
 */
internal fun restoredPhase(phase: WorkspacePhase): Boolean =
    phase == WorkspacePhase.STARTING || phase == WorkspacePhase.RUNNING

/** Why Android delivered a workspace service start. */
internal fun serviceStartCause(
    action: String?,
    nullIntent: Boolean,
    priorProcess: Boolean,
): String =
    when {
        nullIntent -> "sticky-restart"
        priorProcess -> "stale-start"
        action == WorkspaceService.ACTION_EXIT -> "exit-action"
        action == WorkspaceService.ACTION_START -> "start"
        else -> "other"
    }
