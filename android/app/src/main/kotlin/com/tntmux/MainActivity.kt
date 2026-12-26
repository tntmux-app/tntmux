package com.tntmux

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.ui.AppTheme
import com.tntmux.core.ui.isNight
import com.tntmux.diagnostics.BreadcrumbCode
import com.tntmux.diagnostics.SupportDiagnostics
import com.tntmux.feature.desktop.DesktopRoutes
import com.tntmux.feature.desktop.DesktopView
import com.tntmux.feature.hosts.HostsViewModel
import com.tntmux.feature.keys.SshKeysViewModel
import com.tntmux.feature.settings.CrashPromptDialog
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/** Only a notification's own Open is navigation; Recents relaunching that task is deliberate. */
internal fun deliberateEntry(intent: Intent): Boolean =
    intent.action != WorkspaceService.ACTION_OPEN ||
        intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0

internal const val EXITS_SEEN = "tntmux.exitsSeen"
/** Exit counts are per process: one restored after process death starts afresh. */
internal const val EXITS_PROCESS = "tntmux.exitsProcess"
internal const val SOFT_KEYBOARD = "tntmux.softKeyboard"
internal const val FULLSCREEN_SCALES = "tntmux.fullscreenScales"

class MainActivity : ComponentActivity() {
    private var exitsSeen = 0L
    private val notificationOpen = mutableIntStateOf(0)
    // The routes that the desktop's drawer and popups ask for.
    private val desktopRequests = MutableSharedFlow<DesktopRequest>(extraBufferCapacity = 8)
    internal val notificationsGranted = mutableStateOf(false)
    private val notifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshNotificationAccess()
        }

    /**
     * Whether Android shows the app's notifications, into the workspace, which the banners and the
     * service follow: the permission (Android 13+) and the app's own switch, which older versions
     * have alone.
     */
    private fun refreshNotificationAccess() {
        appGraph.workspace.notificationAccess(
            (Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED) &&
                NotificationManagerCompat.from(this).areNotificationsEnabled(),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Before API 35, edge to edge is opt-in. With it, the window passes on the IME insets that
        // the Compose root's
        // safe-drawing padding and the desktop's keyboard-gated extra-keys row depend on. The bar
        // icons follow the
        // system theme, as AppTheme does, and a change of theme recreates the activity.
        // (SystemBarStyle.auto isn't
        // used, since it also turns on the navigation bar's contrast scrim.)
        val night = resources.configuration.isNight()
        val bars =
            if (night) SystemBarStyle.dark(Color.TRANSPARENT)
            else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        val services = appGraph
        // A recreated Activity keeps the Exit count it had seen, so an Exit completing
        // around recreation still closes the app instead of reconnecting it.
        exitsSeen =
            savedInstanceState
                ?.takeIf { it.getInt(EXITS_PROCESS) == android.os.Process.myPid() }
                ?.getLong(EXITS_SEEN) ?: services.collection.exits.value
        // Only treat ACTION_OPEN as a fresh notification tap on initial creation; configuration
        // recreations keep the existing route back stack while preserving intent.action for
        // deliberateEntry().
        if (savedInstanceState == null && intent.action == WorkspaceService.ACTION_OPEN) {
            notificationOpen.intValue++
        }
        val hostsViewModel =
            ViewModelProvider(this, hostsViewModelFactory(services))[HostsViewModel::class.java]
        val sshKeysViewModel =
            ViewModelProvider(this, sshKeysViewModelFactory(services))[SshKeysViewModel::class.java]
        val sessionViewModelFactory = { host: SavedHost ->
            sessionListViewModelFactory(services, host)
        }

        // A completed Exit closes the app; the next deliberate open reconnects every tile.
        // On the Activity's own scope: closing must not wait for composition.
        lifecycleScope.launch {
            services.collection.exits.collect { if (it != exitsSeen) finish() }
        }
        // The desktop is Views on its own GL surface (docs/rendering.md, "The GL desktop"). The
        // other routes are
        // Compose, drawn over it and shown only while one of them is on screen.
        val desktop =
            DesktopView(
                    this,
                    services.collection,
                    services.tilePicker,
                    services.tileReconnector,
                    panels = appDesktopPanels,
                    energy = services.energy,
                    tileRates = services.tileRates,
                )
                .apply {
                    visibility = View.GONE
                    // A requested soft keyboard survives recreation in the saved state.
                    softKeyboardRequested = savedInstanceState?.getBoolean(SOFT_KEYBOARD) ?: false
                    // Fullscreen's pinch scales, one per tile, outlive the process in the saved
                    // state. The workspace takes
                    // them only before it loads.
                    savedInstanceState?.getBundle(FULLSCREEN_SCALES)?.let { saved ->
                        services.collection.restoreFullscreenScales(
                            saved.keySet().associateWith { saved.getFloat(it) },
                        )
                    }
                    enableNotifications = this@MainActivity::enableNotifications
                    this.routes =
                        object : DesktopRoutes {
                            override fun connections() {
                                desktopRequests.tryEmit(DesktopRequest.Connections)
                            }

                            override fun settings() {
                                desktopRequests.tryEmit(DesktopRequest.Settings)
                            }

                            override fun chooseSession(tile: SavedTile) {
                                desktopRequests.tryEmit(DesktopRequest.ChooseSession(tile))
                            }

                            override fun chooseHost(tile: SavedTile) {
                                desktopRequests.tryEmit(DesktopRequest.ChooseHost(tile))
                            }

                            override fun hostSettings(hostId: String) {
                                desktopRequests.tryEmit(DesktopRequest.HostSettings(hostId))
                            }
                        }
                }
        // Its own id: Compose saves each view's state (the back stack, the routes' saveables) under
        // it.
        val routes = ComposeView(this).apply { id = R.id.routes }
        desktopView = desktop
        // The banners follow the workspace's notification access, which Android's broadcast also
        // sets while the app stays
        // resumed (split screen with Settings).
        services.workspace.notificationsAllowed
            .onEach { allowed ->
                notificationsGranted.value = allowed
                desktop.notificationsGranted = allowed
            }
            .launchIn(lifecycleScope)
        routesView = routes
        val root =
            FrameLayout(this).apply {
                addView(
                    desktop,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
                addView(
                    routes,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
        setContentView(root)
        // Mount the crash-prompt ComposeView only when an unacknowledged crash exists so normal
        // launches keep zero extra Compose views attached.
        var crashPromptView: ComposeView? = null
        services.crashes.unacknowledgedCrash
            .onEach { crash ->
                if (crash == null) {
                    crashPromptView?.let { existing ->
                        root.removeView(existing)
                        existing.disposeComposition()
                    }
                    crashPromptView = null
                } else {
                    val prompt =
                        crashPromptView
                            ?: ComposeView(this)
                                .apply { id = R.id.crash_prompt }
                                .also {
                                    crashPromptView = it
                                    root.addView(
                                        it,
                                        FrameLayout.LayoutParams(
                                            FrameLayout.LayoutParams.MATCH_PARENT,
                                            FrameLayout.LayoutParams.MATCH_PARENT,
                                        ),
                                    )
                                }
                    prompt.setContent {
                        val item = remember(crash) { crash.toRecentCrashItem() }
                        AppTheme {
                            CrashPromptDialog(
                                crash = item,
                                onViewAndShare = {
                                    services.crashes.acknowledge(crash.id)
                                    desktopRequests.tryEmit(DesktopRequest.CrashReport(crash.id))
                                },
                                onDismiss = { services.crashes.acknowledge(crash.id) },
                            )
                        }
                    }
                }
            }
            .launchIn(lifecycleScope)
        routes.setContent {
            AppTheme {
                Surface(modifier = Modifier.safeDrawingPadding()) {
                    TntmuxNavigation(
                        hostsViewModel = hostsViewModel,
                        sshKeysViewModel = sshKeysViewModel,
                        sessionViewModelFactory = sessionViewModelFactory,
                        terminalService = services.terminalService,
                        collection = services.collection,
                        onOpenedCollection = ::requestNotificationsOnce,
                        tilePicker = services.tilePicker,
                        notificationOpenRequest = notificationOpen.intValue,
                        notificationsGranted = notificationsGranted.value,
                        onEnableNotifications = ::enableNotifications,
                        onDesktopShown = ::desktopShown,
                        onReopenDrawer = desktop::openDrawerImmediately,
                        desktopRequests = desktopRequests,
                        energy = services.energy,
                        serviceForeground = { services.workspace.hasForegroundOwner },
                        crashes = services.crashes,
                        configTransfer = services.configTransfer,
                    )
                }
            }
        }
    }

    private lateinit var desktopView: DesktopView
    private lateinit var routesView: ComposeView

    // Each composed collection route, while it is composed (two may overlap, as in a back gesture's
    // peek).
    private var desktopRoutes = 0
    private var destroying = false

    /**
     * A collection route came on screen or left it: the desktop shows while one is, else the
     * Compose routes do.
     */
    private fun desktopShown(shown: Boolean) {
        desktopRoutes += if (shown) 1 else -1
        // Disposing the old composition must not remove its surface before window replacement.
        if (isFinishing || isChangingConfigurations || destroying) return
        val desktop = desktopRoutes > 0
        if (desktopView.shown != desktop) {
            SupportDiagnostics.ring.record(
                BreadcrumbCode.DESKTOP_SHOWN,
                arg0 = if (desktop) 1 else 0,
            )
        }
        desktopView.shown = desktop
        desktopView.visibility = if (desktop) View.VISIBLE else View.GONE
        routesView.visibility = if (desktop) View.GONE else View.VISIBLE
    }

    // A hardware keyboard's shortcut acts before any view, the focused terminal included, takes its
    // key. (Lint's
    // RestrictedApi is wrong here: androidx.core's ComponentActivity is library-only as a whole, so
    // lint flags even a
    // subclass's super call to its public override of Activity's method.)
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        desktopView.shortcut(event) || super.dispatchKeyEvent(event)

    override fun onDestroy() {
        destroying = true
        // The app-wide reconnect sheet stays open over a recreation, not past Exit.
        if (isFinishing) appGraph.tileReconnector.close()
        desktopView.release()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == WorkspaceService.ACTION_OPEN) notificationOpen.intValue++
    }

    override fun onStop() {
        super.onStop()
        SupportDiagnostics.ring.record(
            BreadcrumbCode.ACTIVITY_STOP,
            arg0 = if (isChangingConfigurations) 1 else 0,
        )
        if (!isChangingConfigurations) {
            appGraph.crashes.onForegroundChanged(false)
            appGraph.collection.backgrounded()
        }
    }

    override fun onStart() {
        super.onStart()
        SupportDiagnostics.ring.record(BreadcrumbCode.ACTIVITY_START)
        appGraph.crashes.onForegroundChanged(true)
        appGraph.workspace.uiForegrounded()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(EXITS_SEEN, exitsSeen)
        outState.putInt(EXITS_PROCESS, android.os.Process.myPid())
        outState.putBoolean(SOFT_KEYBOARD, desktopView.softKeyboardRequested)
        val scales = appGraph.collection.state.value.fullscreenScales
        if (scales.isNotEmpty())
            outState.putBundle(
                FULLSCREEN_SCALES,
                Bundle().apply { scales.forEach { (tile, scale) -> putFloat(tile, scale) } },
            )
    }

    override fun onResume() {
        super.onResume()
        val collection = appGraph.collection
        if (collection.exits.value != exitsSeen) {
            finish()
            return
        }
        // A stopped Activity may start before its queued onNewIntent callback.
        // Classify only after that callback has installed the current intent.
        collection.foregroundEntry(deliberate = deliberateEntry(intent))
        refreshNotificationAccess()
    }

    private fun requestNotificationsOnce() {
        if (
            Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
        )
            return
        if (!notificationsRequested()) requestNotifications()
    }

    private fun notificationsRequested() =
        getSharedPreferences("workspace_notifications", MODE_PRIVATE).getBoolean("requested", false)

    private fun requestNotifications() {
        getSharedPreferences("workspace_notifications", MODE_PRIVATE)
            .edit()
            .putBoolean("requested", true)
            .apply()
        notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /**
     * The notifications banner's tap: Android's prompt while it may still show (never asked, or
     * denied once), else the app's notification settings, where they can always be turned on.
     */
    private fun enableNotifications() {
        if (
            Build.VERSION.SDK_INT >= 33 &&
                (!notificationsRequested() ||
                    shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))
        ) {
            requestNotifications()
        } else {
            try {
                startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
                )
            } catch (_: ActivityNotFoundException) {
                // A Settings app without that screen: the app's details, one tap from its
                // notifications.
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null),
                    ),
                )
            }
        }
    }
}
