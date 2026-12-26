package com.tntmux.core.testing

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.tntmux.core.connections.CreatedWindow
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.TmuxTargetService
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.connections.toCore
import com.tntmux.core.data.HostRepository
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.key
import com.tntmux.core.model.sortedHosts
import com.tntmux.core.ui.DialogHost
import com.tntmux.core.ui.LocalDialogHost
import com.tntmux.core.ui.R
import com.tntmux.core.workspace.CollectionCoordinator
import com.tntmux.core.workspace.ExitBarrier
import com.tntmux.core.workspace.RecoveryPolicy
import com.tntmux.core.workspace.TerminalConnection
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalEngineFactory
import com.tntmux.core.workspace.TerminalListener
import com.tntmux.core.workspace.TerminalService
import com.tntmux.core.workspace.WorkspaceCoordinator
import com.tntmux.core.workspace.WorkspaceNetwork
import com.tntmux.core.workspace.toCore
import com.tntmux.ffi.SessionSnapshot
import com.tntmux.programs.ProgramPlugin
import com.tntmux.programs.Programs
import com.tntmux.terminal.engine.TermlibTerminalEngineFactory
import com.tntmux.terminal.termlib.TerminalOutputPacing
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController

abstract class ComposeHostTest {
    @get:Rule val compose = createEmptyComposeRule()
    lateinit var activity: ActivityController<ComponentActivity>

    // AGP's binary local-test resource APK omits test-dependency activities.
    // The standard Robolectric controller owns this real host Activity instead;
    // no test Activity or test runtime is packaged in an app variant.
    @Before
    fun openHostActivity() {
        activity = Robolectric.buildActivity(ComponentActivity::class.java)
        activity.get().setTheme(R.style.Theme_Tntmux)
        activity.setup()
    }

    @After
    fun closeHostActivity() {
        if (::activity.isInitialized) activity.close()
    }

    val alpha = SavedHost("alpha-id", "Alpha", "alpha.tail", user = "tim")
    val beta =
        SavedHost("beta-id", "Beta", "beta.tail", port = 2222, user = "other", favorite = true)

    /**
     * For code before any compose root exists (before [content], or before a desktop's own
     * ComposeView), where `compose.runOnIdle` waited 2 s for one: publishes state changes, runs the
     * main looper, then [block] on the main thread. Once a root exists, use `runOnIdle`, which also
     * runs pending recompositions.
     */
    fun <T> onMain(block: () -> T): T = compose.runOnUiThread {
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idle()
        block()
    }

    /**
     * Runs the main looper [millis] of its time ahead, on the main thread: for tests that drive the
     * looper themselves, where waiting for Compose to idle would wait for a root (see [onMain]).
     */
    fun idle(millis: Long) = compose.runOnUiThread {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
    }

    // The in-place dialogs' host of the last content.
    var dialogHost: InPlaceDialogHost? = null

    fun content(body: @Composable () -> Unit) {
        activity.get().setContent {
            val dialogs = remember { InPlaceDialogHost() }.also { dialogHost = it }
            CompositionLocalProvider(LocalDialogHost provides dialogs) {
                Box(Modifier.fillMaxSize()) {
                    body()
                    dialogs.Render()
                }
            }
        }
    }
}

/** Provides a workspace backed by fake connections and the host test clock. */
abstract class WorkspaceComposeHostTest : ComposeHostTest() {
    protected open fun nativeTerminalEngine(): TerminalEngineFactory =
        error("This workspace test uses fake terminal engines")

    fun workspaceFixture(
        saved: SavedCollection,
        presented: Boolean = false,
        preferences: SavedPreferences = SavedPreferences(keysWithoutKeyboard = false),
    ): SavedWorkspaceFixture =
        SavedWorkspaceFixture(saved, presented = presented, preferences = preferences)

    fun collectionHosts(
        catalog: MutableStateFlow<HostCatalog>,
        snapshotGate: CompletableDeferred<Unit>? = null,
    ) =
        object : HostRepository {
            override val catalog = catalog

            override suspend fun snapshot(): HostCatalog {
                snapshotGate?.await()
                return catalog.value
            }

            override suspend fun upsert(host: SavedHost) {
                catalog.value = HostCatalog(hosts = listOf(host))
            }

            override suspend fun delete(id: String) {
                catalog.value = HostCatalog()
            }

            override suspend fun setFavorite(id: String, favorite: Boolean) = Unit

            // Its upsert replaces the catalog: a color changes only its host's.
            override suspend fun setBarColor(id: String, color: String?) {
                require(catalog.value.hosts.any { it.id == id }) { "Host no longer exists" }
                catalog.value =
                    catalog.value.copy(
                        hosts =
                            catalog.value.hosts.map {
                                if (it.id == id) it.copy(barColor = color) else it
                            },
                    )
            }

            override suspend fun replaceAll(hosts: List<SavedHost>) {
                catalog.value = HostCatalog(hosts = sortedHosts(hosts))
            }
        }

    /**
     * Creates a saved workspace backed by fake connections and an optional host terminal. Its
     * tiles' program plugins come from [plugins].
     */
    open inner class SavedWorkspaceFixture(
        saved: SavedCollection,
        native: Boolean = false,
        transformSnapshot: (SessionSnapshot) -> SessionSnapshot = { it },
        clock: (() -> Long)? = null,
        policy: RecoveryPolicy? = null,
        presented: Boolean = false,
        preferences: SavedPreferences = SavedPreferences(keysWithoutKeyboard = false),
        plugins: List<ProgramPlugin> = Programs.all,
    ) {
        private val desktopStandIn = Any()

        // Without termlib's host library a native attach fails inside a coroutine, and recovery
        // retries it until the
        // test runner gives up. Fail at once instead (scripts/dev/test.py passes the library). Only
        // look for it:
        // termlib loads it, and a JVM's Robolectric sandboxes can't each load the same library.
        init {
            val library = System.mapLibraryName("jni_cb_term")
            check(
                !native ||
                    System.getProperty("java.library.path")
                        .orEmpty()
                        .split(java.io.File.pathSeparator)
                        .any { java.io.File(it, library).isFile },
            ) {
                "No $library on java.library.path: run tests with scripts/dev/test.py"
            }
        }

        val tasks = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val catalog = MutableStateFlow(HostCatalog(hosts = listOf(host(), beta)))
        val repository = collectionHosts(catalog)
        val repo = CollectionFakeRepository(saved)
        val preferencesRepo = FakePreferencesRepository(preferences)
        val raw = FakeTerminalService()
        var checkGate: CompletableDeferred<Unit>? = null
        var checkFailure: Exception? = null
        val service =
            object : TerminalService by raw {
                override suspend fun checkHost(host: SavedHost) {
                    checkGate?.await()
                    checkFailure?.let { throw it }
                }

                override suspend fun openChecked(
                    host: SavedHost,
                    sessionId: ULong,
                    expected: com.tntmux.ffi.SessionIdentity?,
                    listener: TerminalListener,
                ): TerminalConnection {
                    raw.connections +=
                        FakeConnection(
                            transformSnapshot(
                                snapshot()
                                    .copy(
                                        sessionId = sessionId,
                                        sessionName =
                                            if (sessionId == 43uL) "Monitoring" else "Development",
                                        identity = identity.toCore(),
                                        windows =
                                            snapshot().windows.map { w ->
                                                if (sessionId == 43uL)
                                                    w.copy(
                                                        id = 3u,
                                                        panes = w.panes.map { it.copy(id = 8u) },
                                                    )
                                                else w
                                            },
                                    ),
                            ),
                        )
                    return raw.openChecked(host, sessionId, expected, listener)
                }
            }
        private val exitBarrier = ExitBarrier()

        /** Answers the workspace's foreground start, as Android does: by default, it starts. */
        var startService: (Long) -> Unit = { epoch -> workspace.serviceStarted(epoch) }
        val workspace: WorkspaceCoordinator =
            WorkspaceCoordinator(
                service,
                tasks,
                { epoch -> startService(epoch) },
                network = WorkspaceNetwork { AutoCloseable {} },
                recoveryPolicy = policy ?: RecoveryPolicy(),
                monotonicMillis = clock ?: { System.nanoTime() / 1_000_000 },
                hostCatalog = catalog,
                energy = NoWorkspaceEnergy,
                exitBarrier = exitBarrier,
                createController = { host, id, target, owner, energy, boundary, scope ->
                    TerminalController(
                            host,
                            id,
                            target,
                            owner,
                            energy,
                            boundary,
                            if (native) nativeTerminalEngine()
                            else TerminalEngineFactory { FakeTerminalEngine() },
                            plugins,
                            scope,
                            Dispatchers.Main.immediate,
                            detachDispatcher = Dispatchers.Main.immediate,
                            freshLiveReporter = {},
                        )
                        .also { if (presented) it.showPresentation(desktopStandIn) }
                },
            )
        var clientSizes = com.tntmux.core.connections.TmuxClientService { _, _ -> emptyList() }
        val owner =
            CollectionCoordinator(
                repo,
                preferencesRepo,
                repository,
                workspace,
                tasks,
                exitBarrier,
                clients =
                    com.tntmux.core.connections.TmuxClientService { host, identity ->
                        clientSizes.clientSizes(host, identity)
                    },
                sessions = SessionService { emptyList() },
            )

        val connectionOpenCount: Int
            get() = raw.openCalls

        fun windowSizeRequestCounts(): List<Int> = raw.connections.map { it.windowSizes.size }

        fun close() {
            workspace.disconnectAll()
            tasks.cancel()
        }
    }

    fun desktopCollection() =
        twoTileCollection()
            .copy(
                focusedTileId = "a",
                tiles =
                    twoTileCollection().tiles.mapIndexed { index, tile ->
                        tile.copy(bounds = TileRect(index * 220f, 0f, 180f, 240f))
                    },
                viewport = DesktopViewport(),
            )

    fun connectionsRow(id: String) =
        SemanticsMatcher("Connections row $id") {
            it.config
                .getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.TestTag) {
                    null
                }
                ?.startsWith("Tile $id: ") == true
        }

    /** A Connections row's overflow action, such as Fullscreen or Close tile. */
    fun tileAction(id: String, action: String) {
        compose
            .onNode(
                hasContentDescription("More actions for", substring = true) and
                    hasAnyAncestor(connectionsRow(id)),
            )
            .performScrollTo()
            .performClick()
        compose.onNode(hasText(action) and hasAnyAncestor(isPopup())).performClick()
    }

    fun textEditor(view: View = activity.get().window.decorView): View? {
        if (view.onCheckIsTextEditor()) return view
        if (view is ViewGroup)
            for (index in 0 until view.childCount) textEditor(view.getChildAt(index))?.let {
                return it
            }
        return null
    }

    /**
     * Waits out `WindowSizing`'s 250 ms resize debounce until [ready] holds and no grid edit or
     * fullscreen fit is in flight. `FakeConnection.sizeWindow` reseeds the pane screen when the
     * debounced resize fires, so call this before asserting or rewriting screen state.
     */
    fun settleGrid(owner: TerminalController, ready: (TerminalController) -> Boolean) {
        compose.waitUntil(3_000) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            ready(owner) && !owner.gridUpdate.value.pending
        }
    }

    /**
     * Dispatches a real Android IME inset as the soft keyboard reports it. Robolectric fakes IME
     * insets (they never hide automatically) and never grants window focus, so call
     * `keyboard(false)` and [textEditor] input helpers explicitly to model device behavior.
     */
    fun keyboard(visible: Boolean) = compose.runOnIdle {
        activity
            .get()
            .window
            .decorView
            .dispatchApplyWindowInsets(
                android.view.WindowInsets.Builder()
                    .setInsets(
                        android.view.WindowInsets.Type.ime(),
                        android.graphics.Insets.of(0, 0, 0, if (visible) 120 else 0),
                    )
                    .setVisible(android.view.WindowInsets.Type.ime(), visible)
                    .build(),
            )
    }

    class PickerTargets : TmuxTargetService {
        val calls = mutableListOf<String>()
        var gate: CompletableDeferred<Unit>? = null
        var failure: Exception? = null
        private var sessions = 0uL

        /** Each created session is session 44+n with its own window 12+n. */
        override suspend fun newSession(host: SavedHost, name: String): CreatedWindow {
            calls += "session:$name"
            gate?.await()
            failure?.let { throw it }
            val n = sessions++
            return CreatedWindow(
                session(44uL + n).copy(displayName = name, name = name),
                WindowSummary(12uL + n, 0u, "", true),
            )
        }

        override suspend fun newWindow(
            host: SavedHost,
            session: SessionSummary,
            name: String,
        ): CreatedWindow {
            calls += "window:${session.id}:$name"
            gate?.await()
            failure?.let { throw it }
            return CreatedWindow(session, WindowSummary(9u, 2u, name, false, name))
        }
    }

    /** A tap at ([x], [y]) on [view], by a finger or another [tool]. */
    fun tap(
        view: android.view.View,
        x: Float,
        y: Float,
        tool: Int = android.view.MotionEvent.TOOL_TYPE_FINGER,
    ) {
        touchView(view, android.view.MotionEvent.ACTION_DOWN, Triple(0, x, y), tool = tool)
        touchView(view, android.view.MotionEvent.ACTION_UP, Triple(0, x, y), tool = tool)
    }

    // When the touch in progress came down ([touchView]).
    var touchDownTime = 0L

    /**
     * Dispatches a touch to [view] on the main thread: fingers as (pointer id, x, y), the one going
     * down or up at [index]. The desktop's tests drive the main looper themselves, since waiting
     * for Compose to idle times out (2 s) there.
     */
    fun touchView(
        view: android.view.View,
        action: Int,
        vararg fingers: Triple<Int, Float, Float>,
        index: Int = 0,
        tool: Int = android.view.MotionEvent.TOOL_TYPE_FINGER,
    ) = compose.runOnUiThread {
        if (action == android.view.MotionEvent.ACTION_DOWN)
            touchDownTime = android.os.SystemClock.uptimeMillis()
        val properties =
            fingers
                .map { (id, _, _) ->
                    android.view.MotionEvent.PointerProperties().apply {
                        this.id = id
                        toolType = tool
                    }
                }
                .toTypedArray()
        val coords =
            fingers
                .map { (_, x, y) ->
                    android.view.MotionEvent.PointerCoords().apply {
                        this.x = x
                        this.y = y
                        pressure = 1f
                    }
                }
                .toTypedArray()
        val pointer =
            action == android.view.MotionEvent.ACTION_POINTER_DOWN ||
                action == android.view.MotionEvent.ACTION_POINTER_UP
        val event =
            android.view.MotionEvent.obtain(
                touchDownTime,
                android.os.SystemClock.uptimeMillis(),
                if (pointer)
                    action or (index shl android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                else action,
                fingers.size,
                properties,
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                android.view.InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
        view.dispatchTouchEvent(event)
        event.recycle()
    }
}

/** Uses termlib for desktop tests that exercise the real terminal renderer. */
abstract class DesktopComposeHostTest : WorkspaceComposeHostTest() {
    override fun nativeTerminalEngine(): TerminalEngineFactory = TermlibTerminalEngineFactory

    @After
    fun resetTerminalOutputPacing() {
        TerminalOutputPacing.maxOutputFps = null
    }
}

/**
 * Presents `AppDialog` inside the test activity window (no separate dialog window) for Compose
 * semantics and action assertions. Simulate Back or an outside tap with `compose.runOnIdle {
 * dialogHost!!.requestDismiss() }`; test text-field dialogs in plain `content {}`.
 */
class InPlaceDialogHost : DialogHost {
    private val dialogs = mutableStateListOf<Pair<Any, @Composable () -> Unit>>()
    // Each shown dialog's latest dismissal request, the topmost last.
    private val dismissals = mutableListOf<Pair<Any, androidx.compose.runtime.State<() -> Unit>>>()

    /** What Back or a tap outside asks of the topmost dialog. */
    fun requestDismiss() = dismissals.last().second.value()

    @Composable
    fun Render() {
        dialogs.toList().forEach { it.second() }
    }

    @Composable
    override fun Show(
        onDismissRequest: () -> Unit,
        title: @Composable () -> Unit,
        text: @Composable () -> Unit,
        confirmButton: @Composable () -> Unit,
        dismissButton: @Composable () -> Unit,
    ) {
        val key = remember { Any() }
        val dismiss = rememberUpdatedState(onDismissRequest)
        val render =
            rememberUpdatedState<@Composable () -> Unit> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Surface {
                        Column(Modifier.padding(16.dp)) {
                            title()
                            text()
                            Row {
                                dismissButton()
                                confirmButton()
                            }
                        }
                    }
                }
            }
        DisposableEffect(key) {
            dialogs += key to { render.value() }
            dismissals += key to dismiss
            onDispose {
                dialogs.removeAll { it.first === key }
                dismissals.removeAll { it.first === key }
            }
        }
    }
}

/** Robolectric never grants window focus; a focused window for cursor blink tests. */
object FocusedWindow : androidx.compose.ui.platform.WindowInfo {
    override val isWindowFocused = true
}

/** A window whose focus a test can change. */
class TestWindow(focused: Boolean) : androidx.compose.ui.platform.WindowInfo {
    val focused = mutableStateOf(focused)
    override val isWindowFocused: Boolean
        get() = focused.value
}
