package com.tntmux.feature.desktop

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.text.format.DateFormat
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.OUTPUT_CAP_FPS
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.withTileBounds
import com.tntmux.core.ui.AppTheme
import com.tntmux.core.ui.openWebLink
import com.tntmux.core.workspace.NavigationKind
import com.tntmux.core.workspace.NavigationRequest
import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.PasteRequestResult
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.TileReconnector
import com.tntmux.core.workspace.WorkspaceCommands
import com.tntmux.core.workspace.WorkspaceEnergy
import com.tntmux.core.workspace.WorkspacePhase
import com.tntmux.core.workspace.fullscreenNeighbour
import com.tntmux.core.workspace.grid
import com.tntmux.core.workspace.keysProgram
import com.tntmux.core.workspace.navigationRequest
import com.tntmux.core.workspace.run
import com.tntmux.core.workspace.signInHost
import com.tntmux.core.workspace.staleEpochMillis
import com.tntmux.core.workspace.stripCommit
import com.tntmux.terminal.gl.TerminalFontGeometry
import com.tntmux.terminal.gl.TerminalGlDesktopTerminal
import com.tntmux.terminal.gl.TerminalGlDesktopView
import com.tntmux.terminal.gl.TerminalGlPreview
import com.tntmux.terminal.termlib.TerminalBreadcrumb
import com.tntmux.terminal.termlib.TerminalDiagnostics
import com.tntmux.terminal.termlib.TerminalFrameRateBoost
import com.tntmux.terminal.termlib.TerminalOutputPacing
import java.util.IdentityHashMap
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.connectbot.terminal.ScrollController

/**
 * The desktop's View: the saved collection on one GL surface, under a camera that pans and zooms,
 * with fullscreen and its swipes between the desktop's tiles. It lays out the tiles, draws them,
 * takes touches and keys, and gives accessibility services a virtual tree (docs/rendering.md, "The
 * GL desktop").
 *
 * Its children, lowest first, are the GL desktop ([TerminalGlDesktopView], in `:termlib`), the
 * empty desktop's menu target, the extra-keys row, the alerts strip, and a [ComposeView] for the
 * popups ([DesktopPopups]). The popups' view shows only while a popup is open or the workspace is
 * unavailable. Compose draws only the popups, never the desktop's frames. The rest of the desktop
 * lives in this package:
 * - state: [DesktopStateHolder] keeps the desktop's state between frames, touches, and keys;
 * - layout: [desktopLayout] places the desktop's tiles, [desktopPanes] places a tile's panes, and
 *   [desktopScene] makes each frame's [DesktopScene];
 * - drawing: [DesktopRenderer] draws each scene: the panes' GL terminals, and the title bars,
 *   grips, notices, and marks that [DesktopChromePainter] turns into GL items;
 * - touch: [DesktopTouch] decides each touch on the desktop, and [TileTerminalTouch] decides the
 *   touches on the focused terminal. [TileDrag], [EdgePull], and [TitleSwipe] follow a tile's drag,
 *   an edge's pull, and a swipe on the fullscreen title, and [FullscreenStrip] moves between
 *   fullscreen tiles;
 * - accessibility: [desktopTree] builds the tree from the scene, and [DesktopAccessibilityProvider]
 *   serves it;
 * - frame rates: [FrameRateClassifier] sets each tile's output frame rate by how it's watched.
 *
 * DesktopView reads and changes the collection through its [WorkspaceCommands]. It watches the
 * collection, every tile's controller, and what each shown tile draws. When any of them changes, it
 * lays the desktop out again on the next animation frame, at most once a frame, and the renderer
 * sets the chrome and the terminals' places together, in one [TerminalGlDesktopView.update] block.
 * While [shown], it presents the tiles that show and a few that must stay ready, such as
 * fullscreen's swipe neighbors. A presented tile's output runs, and the others' output pauses after
 * a grace period (docs/behavior/visibility-and-battery.md, "Hidden tiles").
 *
 * Use DesktopView on the main thread. Its coroutines run there too, on a scope that lives from
 * attach to detach. A terminal's snapshots reach the GL thread without passing through the main
 * thread (docs/rendering.md, "UI-thread rules"). Call [release] when you're done with it.
 */
class DesktopView(
    context: Context,
    private val owner: WorkspaceCommands,
    picker: TilePicker,
    private val reconnector: TileReconnector,
    private val panels: DesktopPanels,
    /** The workspace's energy counters, which the window's focus and the user's touches feed. */
    private val energy: WorkspaceEnergy,
    /** The switch over the saved tile-rate rule, which the service's dump turns. */
    private val tileRates: TileRates,
) : FrameLayout(context) {
    private val gl =
        TerminalGlDesktopView(context).also {
            addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
    private val density = resources.displayMetrics.density
    // The target sits directly above the GL surface, below every popup.
    private val menuTargetView =
        DesktopMenuTargetView(context).also {
            addView(it, 1, LayoutParams(it.side, it.side, Gravity.TOP or Gravity.START))
        }

    private val geometry = TerminalFontGeometry(Typeface.MONOSPACE)
    private val chrome = DesktopChromePainter(context)
    private val renderer = DesktopRenderer(gl, chrome)
    /** What the last frame's chrome drew, and where it takes taps. */
    internal var painted = PaintedChrome()
        private set

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        holder.clearZoomTap()
        chrome.configurationChanged(resources)
        schedule()
    }

    private val rates = FrameRateClassifier()
    // The view's scope, from attach to detach; touch, selection, and menu helpers read it safely
    // in case a callback fires across detach.
    private var scope: CoroutineScope? = null
    private val watching = IdentityHashMap<Flow<*>, Job>()
    // The accessibility tree's builder from the last frame. Output that changes what a terminal's
    // lines say rebuilds
    // the tree without rebuilding the desktop: readFlows are the terminals whose lines the tree
    // reads, reading watches
    // them apart from the desktop's flows, and treeDue says a rebuild is already scheduled.
    private var tree: (() -> List<DesktopNode>)? = null
    private val readFlows = ArrayList<Flow<*>>()
    private val reading = IdentityHashMap<Flow<*>, Job>()
    private var treeDue = false
    // A screen reader hears the last lines of the pane that takes keys once they settle (liveAt,
    // livePending, liveTexts), while the tree reads terminal lines. focusLine takes the focus once
    // the tree shows it.
    private var liveAt: Pair<PaneKey, TerminalGlDesktopTerminal>? = null
    private var livePending: Pair<PaneKey, String>? = null
    private var liveTexts: Map<PaneKey, String> = emptyMap()
    private var liveJob: Job? = null
    private var focusLine: String? = null
    private var catalog: Map<String, SavedHost>? = null
    // Gives a stale frame's time in the phone's 12- or 24-hour format. It reads the setting only
    // while a stale frame
    // shows.
    private val staleClock = {
        StaleClock(
            System.currentTimeMillis(),
            locale = resources.configuration.locales[0],
            hour24 = DateFormat.is24HourFormat(context),
        )
    }
    private val presentation = DesktopPresentation(density, ::cell, geometry::wholePixelFont)
    private var viewportFitted = false
    // The scene as last laid out: the desktop's area, its layout, and the tiles that show.
    // It changes as a frame lays the desktop out (update), and as the desktop hides (hideAll).
    private val laidOutScene = MutableStateFlow(DesktopScene(PixelRect(0, 0, 0, 0)))
    internal val scene: StateFlow<DesktopScene> = laidOutScene.asStateFlow()
    private val laidOut: PixelRect
        get() = scene.value.desktop

    // The surface's size when the desktop was last laid out on it.
    private var laidOutSurface = 0 to 0
    private val clipboard =
        TerminalClipboard(
            resources,
            context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager,
        )
    private var released = false
    private var updatePosted = false
    private val update = Runnable {
        updatePosted = false
        update()
    }
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    // The scene's layout and the touch in progress. While the desktop captures a touch, gesture is
    // the camera it shows, drawn as a preview of the last layout, and reach is the area that layout
    // covers for it. restingClass classes the tiles' frame rates once a moving camera rests.
    private val layout: DesktopLayout?
        get() = scene.value.layout

    private var touch: DesktopTouch? = null
    private val fingers = DesktopFingers()
    private var gesture: DesktopViewport? = null
    private var reach: PixelRect? = null
    private var restingClass: Job? = null
    // The holder keeps the desktop's state between frames, touches, and keys, and tileDrag is a
    // tile's drag in progress.
    internal val holder = DesktopStateHolder(MENU_TARGET_DP * density)
    private val keyboard = DesktopKeyboard(gl, clipboard, holder, ::typed, ::schedule)
    private var tileDrag: TileDrag? = null
    private var dragAutoPan: TileDragAutoPan? = null
    private var autoPanPosted = false
    private var autoPanFlushing = false
    private var autoPanLastFrameNanos = -1L
    private val autoPanFrame = Choreographer.FrameCallback { frameTimeNanos ->
        autoPanPosted = false
        stepAutoPan(frameTimeNanos)
    }
    private val cursorFollow =
        DesktopCursorFollow(resources, density, holder, { scope!! }, owner::setViewport, ::schedule)

    /**
     * The tile focused when this touch began. Only that tile has a grip and pan marks to hit
     * ([hits]).
     */
    private var touchFocus: String? = null
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchDownTime = 0L
    private var touchDownZoomEligible = false
    private var touchDownUnfocusedTileId: String? = null
    // A pan mark's drag in progress. The scene holds the area each shown grid can pan over, and
    // where its marks take a finger.
    private var panDrag: GridPanDrag? = null
    private var keyboardOcclusion = 0
    private var lastKeyboardOcclusion = 0
    private var lastKeyboardImeShown = false
    private var lastKeyboardDesktopHeight = 0
    private var lastKeyboardFocusedTile: String? = null
    private var lastKeyboardFullscreenTile: String? = null
    // A touch at an edge, while it may still become the left edge's drawer or the bottom edge's
    // keyboard pull, and the hold that lets it peek.
    private var edge: EdgePull? = null
    private var edgePeek: Job? = null
    // The extra-keys row, above the soft keyboard or at the desktop's bottom.
    private val extraKeys =
        ExtraKeysRowView(context, chrome.palette).also {
            it.visibility = GONE
            addView(
                it,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM),
            )
        }
    private val alerts =
        DesktopAlerts(context, chrome.palette, extraKeys) { enableNotifications() }
            .also {
                addView(
                    it,
                    LayoutParams(
                        LayoutParams.MATCH_PARENT,
                        LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM,
                    ),
                )
            }
    // The Compose popups over the desktop, such as the drawer with its panels, the tile menu with
    // its dialogs, and the extra-keys editor. Their view shows while one is open or the workspace
    // is unavailable.
    private val menus =
        DesktopMenus(
            owner,
            picker,
            reconnector,
            { catalog?.get(it) },
            { routesHost.chooseSession(it) },
            { scope },
            { shown },
            { openWebLink(context, it) },
            clipboard::copySelection,
            { bindings.runAction(it) },
            { id ->
                owner.focus(id)
                terminalTouch.bypassMouseTile = id
            },
            ::schedule,
        )
    internal val popups: DesktopPopups
        get() = menus.popups

    private val menuTouch =
        DesktopMenuTouch(
            menuTargetView,
            holder,
            popups,
            { scope!! },
            { performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) },
            { touch = null },
        )
    private var gestureExclusion: List<PixelRect> = emptyList()
    private val popupsView =
        ComposeView(context).also {
            // An id of its own, distinct from the routes' views, because Compose saves each view's
            // state under its id.
            it.id = R.id.desktop_popups
            it.visibility = GONE
            addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
    /**
     * The app's routes that the drawer opens, such as Connections and the session list. Set it
     * before the desktop shows.
     */
    var routes: DesktopRoutes? = null
    private val routesHost =
        object : DesktopRoutes {
            override fun connections() {
                routes!!.connections()
            }

            override fun settings() {
                routes!!.settings()
            }

            override fun chooseSession(tile: SavedTile) {
                routes!!.chooseSession(tile)
            }

            override fun chooseHost(tile: SavedTile) {
                routes!!.chooseHost(tile)
            }

            override fun hostSettings(hostId: String) {
                routes!!.hostSettings(hostId)
            }
        }
    private val drawerHost =
        object : DesktopDrawerHost {
            override fun toggleKeyboard() {
                softKeyboardRequested = !softKeyboardRequested
            }

            // The drawer's navigation shares the one-at-a-time gate with fullscreen's swipes.
            override fun navigate(request: NavigationRequest) {
                stripNavigation().go(request)
            }

            override fun locate(tileId: String) = this@DesktopView.locate(tileId)

            override val resizePanes = { paneEditor.toggle(PaneEditMode.RESIZE) }
            override val rearrangePanes = { paneEditor.toggle(PaneEditMode.REARRANGE) }
            override val endPaneEdit = { paneEditor.toggle(PaneEditMode.NONE) }
        }
    private val paneEditor = DesktopPaneEditor(chrome, popups, density, slop, ::schedule)
    private val bindings: DesktopBindings =
        DesktopBindings(
            owner,
            holder,
            menus,
            drawerHost,
            { layout },
            ::pasteToFocusedTile,
            gl::endComposition,
            ::schedule,
        )
    private val keyRow =
        DesktopExtraKeys(
            extraKeys,
            owner,
            holder,
            geometry,
            keyboard,
            bindings::runAction,
            { popups.keyEditor = true },
            ::keepAboveExtraKeys,
        )
    // The program recognized in each shown tile, which its chip names
    // (docs/program-plugins.md, "Detection, overrides, and the title bar").
    private val programLabels = HashMap<String, String>()
    // The selection toolbar's actions, for the races in which one comes once its selection has
    // gone: as a finger holds, when no toolbar shows, or in the frame that hides the toolbar.
    // ast-grep-ignore: kotlin-test-hook -- toolbar actions racing their selection, which no tap can
    internal val selectionHostForTesting: DesktopSelectionHost
        get() = selection

    // The histories of the focused tile's panes, by pane ID.
    // ast-grep-ignore: kotlin-test-hook -- termlib's scroll positions, some shown by no chrome
    internal fun tileHistoriesForTesting(): Map<ULong, ScrollController> =
        terminalTouch.target!!.panes.mapValues { it.value.terminal.scrollController }

    // Turns the spinner of a switching window while any window switches.
    private var spinner: Job? = null
    // Redraws a retrying tile's countdown when its shown second changes, at countdownAt by the
    // workspace's clock.
    private var countdown: Job? = null
    private var countdownAt: Long? = null
    // The virtual accessibility tree: the desktop, its tiles, and their chrome.
    private val accessibility = DesktopAccessibilityProvider(this, ::nodeAction)
    private val selection =
        DesktopSelection(
            gl,
            renderer,
            popups,
            scene,
            clipboard,
            owner::controller,
            { scope!! },
            { performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) },
            { cleared ->
                if (terminalTouch.bypassMouseTile == cleared) terminalTouch.bypassMouseTile = null
            },
            ::schedule,
        )

    private val frameTiles =
        DesktopFrameTiles(
            owner,
            chrome,
            selection,
            presentation,
            staleClock,
            holder::isOverlayDismissed,
        )
    private val paneReader = DesktopPaneReader(renderer, holder, chrome) { liveTexts[it] }

    private val terminalTouch: DesktopTerminalTouch =
        DesktopTerminalTouch(
            gl,
            slop,
            selection,
            paneEditor,
            { scope!! },
            ::swipesAllowed,
            { strip },
            { pinch(it.scale, it.phase) },
            {
                edge?.veto()
                touch?.disarmOneFingerZoom()
            },
            { popups.showLink(it) },
            { performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) },
            { scene.value.desktop.height },
            ::schedule,
            ::postOnAnimation,
        )

    // Fullscreen's strip of the desktop's tiles, and the gate that allows one navigation at a time.
    // titleSwipe is a swipe on the fullscreen tile's title. swipeVelocity tracks the speed of its
    // finger, whose pointer ID is titleSwipePointer.
    private var strip: FullscreenStrip? = null
    private var navigation: StripNavigation? = null
    private var titleSwipe: TitleSwipe? = null
    private var titleSwipePointer = 0
    private var swipeVelocity: VelocityTracker? = null

    /**
     * Whether the app may post notifications. While it may not, and the workspace isn't idle, a
     * banner offers to turn them on.
     */
    var notificationsGranted = true
        set(value) {
            field = value
            schedule()
        }

    /**
     * Runs on a tap on the notifications banner, to show Android's prompt or the app's notification
     * settings.
     */
    lateinit var enableNotifications: () -> Unit

    /** Whether the soft keyboard is requested. The activity keeps it across recreation. */
    var softKeyboardRequested: Boolean
        get() = keyboard.requested
        set(value) {
            keyboard.requested = value
        }

    private val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        energy.windowFocus(focused)
        keyboard.windowFocus(focused)
    }

    /**
     * Whether the desktop is the route on screen. While hidden, it draws nothing and presents no
     * tile.
     */
    var shown = false
        set(value) {
            if (field == value) return
            field = value
            popups.desktopShown = value
            // Hidden under a route, the desktop hides the keyboard at once, while its editor still
            // has the focus. It
            // also closes its popups and the reconnect sheet, and disarms tmux's prefix.
            if (!value) {
                endTouch()
                holder.clearZoomTap()
                stopAutoPan()
                keyboard.hide()
                popups.closeAll()
                reconnector.close()
                holder.disarmPrefix()
            } else if (popups.open) {
                popupsView.visibility = VISIBLE
            }
            observeEnergy()
            schedule()
        }

    /** Reopens the workspace drawer immediately (used when Back returns from a drawer route). */
    fun openDrawerImmediately() {
        popups.drawer.openImmediately()
        if (shown) popupsView.visibility = VISIBLE
        schedule()
    }

    // Whether the energy readout's window-focus listener is on: it is while the desktop is attached
    // and the route on
    // screen.
    private var energyObserved = false
    // Whether the view is attached to a window. Unlike isAttachedToWindow, it's false from the
    // start of
    // onDetachedFromWindow.
    private var attached = false

    init {
        popups.desktopShown = false
        // The popups already sit above the system bars (this view's padding) and the keyboard
        // (their bottom margin), so
        // their panels mustn't pad for them again.
        popupsView.setContent {
            AppTheme {
                Box(Modifier.fillMaxSize().consumeWindowInsets(WindowInsets.safeDrawing)) {
                    DesktopPopupsContent(
                        owner,
                        popups,
                        drawerHost,
                        routesHost,
                        selection,
                        paneEditor.buttons,
                        reconnector,
                        panels,
                    )
                }
            }
        }
        // The app draws edge to edge, so the desktop pads itself clear of the system bars and the
        // display cutout.
        ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
            val bars =
                insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
                )
            // The keyboard's insets change the usable space, never the GL surface's size.
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            keyboardOcclusion = (ime.bottom - bars.bottom).coerceAtLeast(0)
            syncPopupsMargin()
            val visible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (visible != holder.imeShown) {
                TerminalDiagnostics.breadcrumb(
                    TerminalBreadcrumb.IME_VISIBLE,
                    arg0 = if (visible) 1 else 0,
                    arg1 = keyboardOcclusion,
                )
            }
            keyboard.ime(visible)
            // Makes room for the extra-keys row and the alerts strip above it before this layout
            // pass lays the desktop
            // out.
            keepAboveExtraKeys(extraKeysHeight(owner.state.value.saved))
            schedule()
            insets
        }
    }

    /** Releases the desktop's terminals, presentations, and GL surface. */
    fun release() {
        if (released) return
        gl.suspendPresentation()
        hideAll()
        menuTouch.clear()
        released = true
        removeCallbacks(update)
        updatePosted = false
        keyboard.release()
        gl.release()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        scope =
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scope ->
                scope.launch { owner.hostCatalog.collect(::catalogChanged) }
                // A popup that opens or closes on its own (from the drawer's scrim or a panel's
                // Done) changes which touches and keys the desktop takes.
                scope.launch {
                    snapshotFlow {
                        (if (popups.open) 1 else 0) or
                            (if (popups.over) 2 else 0) or
                            (if (popups.covering) 4 else 0) or
                            (if (popups.drawer.open) 8 else 0) or
                            (if (popups.menu != null) 16 else 0)
                    }
                        .collect {
                            if (popups.over) holder.clearZoomTap()
                            schedule()
                        }
                }
                // The reconnect sheet shows while its state says so, and success closes it there. A
                // new frame gives the
                // sheet the tiles as drawn, even when nothing else changed.
                reconnector.state
                    .onEach {
                        popups.reconnecting = it?.tileId
                        schedule()
                    }
                    .launchIn(scope)
            }
        observeEnergy()
        // An accessibility service or touch exploration turning on builds the accessibility tree,
        // and turning off drops
        // it.
        accessibility.listen(::schedule)
        schedule()
    }

    override fun onDetachedFromWindow() {
        attached = false
        removeCallbacks(update)
        updatePosted = false
        laidOutSurface = 0 to 0
        gl.suspendPresentation()
        menuTouch.clear()
        // A camera or tile edit still awaiting its save shows from the saved state once the save
        // lands. Grip taps and
        // notices start afresh.
        holder.forgetGrips()
        holder.dropEdits()
        hideAll()
        observeEnergy()
        // The strip and the navigation gate run on the scope that ends here, so the next attach
        // makes them afresh.
        strip?.cancel()
        strip = null
        navigation = null
        scope?.cancel()
        scope = null
        watching.clear()
        reading.clear()
        accessibility.stopListening()
        super.onDetachedFromWindow()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // Publish the scene before SurfaceView completes a pending redraw.
        if (gl.width to gl.height != laidOutSurface) update()
    }

    /**
     * Listens for window focus for the energy readout while the desktop is shown and attached. The
     * GL surface reports the frames (TerminalRenderTotals).
     */
    private fun observeEnergy() {
        val wanted = shown && attached
        if (wanted == energyObserved) return
        energyObserved = wanted
        if (wanted) {
            viewTreeObserver.addOnWindowFocusChangeListener(focus)
            val focused = hasWindowFocus()
            holder.watchFocus(focused)
            energy.windowFocus(focused)
        } else {
            viewTreeObserver.removeOnWindowFocusChangeListener(focus)
            holder.unwatchFocus()
        }
    }

    private fun catalogChanged(hosts: com.tntmux.core.model.HostCatalog) {
        catalog = hosts.hosts.associateBy { it.id }
        schedule()
    }

    private fun schedule() {
        if (!attached || updatePosted || released) return
        updatePosted = true
        postOnAnimation(update)
    }

    private fun pasteToFocusedTile(tileId: String, controller: TerminalController) {
        if (controller.paneEditMode.value != PaneEditMode.NONE) return
        if (selection.selected != null) selection.clearSelection()
        val result = controller.pasteFromClipboard(clipboard::literalText)
        if (result == PasteRequestResult.QUEUED) {
            val paneId = (controller.state.value as TerminalUiState.Live).paneId
            renderer[PaneKey(tileId, paneId)]?.scrollController?.scrollToBottom()
        }
        showPasteResult(context, result)
    }

    private fun update() {
        val scope = scope ?: return
        if (released) return
        if (updatePosted) {
            removeCallbacks(update)
            updatePosted = false
        }
        val state = owner.state.value
        val saved = state.saved?.withTileBounds()
        // The desktop keeps above the extra-keys row and the alerts strip, which lie over the
        // surface's bottom. Showing
        // or hiding them never resizes the surface, which would show its old frame and leave the
        // rest black until it
        // drew at its new size. The row's height comes from the current state, and the strip's from
        // its last measure,
        // which lays the desktop out again when it changes.
        val extraKeysRoom = extraKeysHeight(saved)
        val desktop =
            PixelRect(
                0,
                0,
                gl.width,
                alerts.desktopHeight(gl.height, keyboardOcclusion, extraKeysRoom),
            )
        // The new area shows at once, with the old layout until this frame lays the tiles out.
        if (desktop != laidOut) {
            if (laidOut.width > 0 && desktop.width != laidOut.width) holder.clearZoomTap()
            laidOutScene.value = scene.value.on(desktop)
        }
        laidOutSurface = gl.width to gl.height
        // The menu target belongs to the desktop size it showed on, while nothing is focused, the
        // workspace isn't exiting, and nothing is open over the desktop. It goes when any of that
        // changes, or the desktop hides.
        val menuPlace = desktop.takeIf {
            shown && saved != null && saved.focusedTileId == null && !state.exiting && !popups.open
        }
        menuTouch.update(menuPlace)
        val flows =
            mutableListOf<Flow<*>>(
                owner.state,
                owner.settings.state,
                owner.connections,
                owner.runtimeVersion,
                owner.reveal,
            )
        readFlows.clear()
        liveAt = null
        syncPopupsMargin()
        popupsView.visibility = if (shown && (popups.open || saved == null)) VISIBLE else GONE
        chrome.beginFrame()
        // The chrome, the terminals' places, and their releases reach the same GL frame.
        gl.update {
            if (!shown) {
                hideAll()
            } else if (saved == null) {
                hideAll()
                renderer.status(
                    desktop,
                    if (state.loading) chrome.strings.loadingWorkspace
                    else chrome.strings.workspaceUnavailable,
                )
            } else {
                show(saved, state.exiting, desktop, extraKeysRoom, flows, scope)
            }
        }
        painted = chrome.endFrame()
        // The accessibility tree reads what the frame drew.
        updateTree()
        watch(scope, flows)
        watch(scope, readFlows, reading, ::refreshTree)
    }

    private fun show(
        saved: SavedCollection,
        exiting: Boolean,
        desktop: PixelRect,
        extraKeysRoom: Int,
        flows: MutableList<Flow<*>>,
        scope: CoroutineScope,
    ) {
        // Set before any terminal takes keys, so a new editor starts with the Keyboard suggestions
        // setting.
        keyboard.applyPreferences(preferences)
        TerminalOutputPacing.maxOutputFps = OUTPUT_CAP_FPS.takeIf {
            preferences.limitOutputFrameRate
        }
        // An exit drops the camera and tile previews and ends the touch.
        if (holder.show(exiting)) endTouch()
        tileDrag?.let { active ->
            if (saved.fullscreenTileId != null || saved.tiles.none { it.id == active.tile.id }) {
                clearTileDrag()
                holder.cancelTileDrag(active.tile.id, active.resize)
            }
        }
        updateKeyboardRevealState(saved, desktop)
        (holder.committed ?: saved.viewport)?.let(holder::syncKeyboardCamera)
        val layout = layoutDesktop(saved, exiting, desktop)
        val controllers = frameTiles.controllers(saved, flows)
        val names =
            tileNames(saved, catalog, chrome.strings.savedHost) { id ->
                controllers[id]?.let {
                    TileLive(it.windows.value, it.binding.value, it.state.value)
                }
            }
        menus.updateTiles(saved, names, controllers)
        revealChosenTile(saved)
        val tileIds = saved.tiles.mapTo(HashSet()) { it.id }
        holder.keepPans(tileIds)
        holder.keepOverlayDismissals(tileIds)
        val spin = spinnerStep()
        val now = owner.monotonicNow()
        val focused = saved.focusedTileId?.let { controllers[it] }
        paneEditor.update(focused, layout, holder, exiting)
        val freezeFullscreenFit =
            layout.fullscreen != null &&
                holder.keyboardRequested &&
                !holder.imeShown &&
                (popups.over || holder.windowFocusInterrupted || holder.restoringInterruptedIme)
        presentation.prepareSizing(
            saved,
            layout,
            controllers,
            owner.state.value.fullscreenScales,
            preferences.wholePixelRows,
            freezeFit = freezeFullscreenFit,
            windowSizing = preferences.windowSizing,
        )
        val inputs =
            frameTiles.read(
                layout,
                controllers,
                names,
                paneEditor.active,
                holder.keyboardRequested,
                exiting,
                popups.covering,
                now,
                flows,
            )
        val next = planScene(desktop, layout, inputs, exiting, now)
        laidOutScene.value = next

        val look = frameLook(saved, layout, next, controllers, inputs, names, spin, flows)
        val selectionShown = renderer.render(next, look, flows)
        if (selectionShown != null) {
            selection.showToolbar(selectionShown.bar)
            if (popups.open) popupsView.visibility = VISIBLE
        }
        val panes =
            paneReader.read(
                next,
                look,
                controllers,
                inputs,
                accessibility.enabled,
                flows,
                readFlows,
            )
        liveAt = panes.live
        val preKeyboardExtraKeys = if (preferences.keysWithoutKeyboard) extraKeysRoom else 0
        val fullDesktopHeight = alerts.desktopHeight(gl.height, 0, preKeyboardExtraKeys)
        cursorFollow.place(
            panes.cursor,
            layout,
            fullDesktopHeight,
            keyboardOcclusion > 0 || holder.imeShown,
        )
        updateFrameTimers(next, now, scope)
        showAlertsAndTrust(next, layout, controllers)
        if (selectionShown == null && selection.selected != null) selection.clearSelection()
        updateGestureExclusion(selectionShown?.handles)
        paneEditor.place()
        renderer.dismissHidden()
        keyboard.target(panes.keyPane, panes.keyTile, scope)
        terminalTouch.place(panes.touch)
        serveKeyboard(saved, focused, exiting, flows, scope)
        menus.updateDrawer(
            saved,
            exiting,
            layout.fullscreen,
            holder,
            focused,
            navigation?.pending != true,
            controllers,
            flows,
        )
        presentation.finish(
            inputs.keys,
            saved,
            controllers,
        )
        updateRates(layout, desktop)
        prepareAccessibility(next, layout, saved, names, panes.terminals, exiting)
    }

    private fun layoutDesktop(
        saved: SavedCollection,
        exiting: Boolean,
        desktop: PixelRect,
    ): DesktopLayout {
        val edited = holder.edited(saved)
        // Fullscreen's strip shows while a tile is fullscreen, except while a camera gesture, or a
        // camera it committed,
        // shows the desktop instead.
        stripFor(
            saved.fullscreenTileId?.takeUnless { holder.committed != null || reach != null },
            desktop.width,
        )
        val shownStrip = strip?.let { DesktopStrip(it.anchor, it.revealed, it.offset) }
        val transient =
            if (saved.fullscreenTileId == null) {
                holder.dragCamera ?: activeKeyboardCamera(saved)
            } else null
        var layout =
            desktopLayout(
                edited,
                desktop.width,
                desktop.height,
                density,
                holder.committed,
                reach,
                saved,
                shownStrip,
                transient,
            )
        // A gesture's camera can show beyond what is laid out. The layout then reaches what shows,
        // plus a margin of
        // half its size on every side, at least half the desktop's, so a pan or pinch lays out now
        // and then rather than
        // on every event.
        gesture?.let { live ->
            val shows = previewedArea(layout.camera, live, desktop.width, desktop.height, density)
            if (!(reach ?: desktop).holds(shows)) {
                val w = maxOf(desktop.width, shows.width) / 2
                val h = maxOf(desktop.height, shows.height) / 2
                reach =
                    desktop.span(
                        PixelRect(
                            shows.left - w,
                            shows.top - h,
                            shows.width + 2 * w,
                            shows.height + 2 * h,
                        ),
                    )
                layout =
                    desktopLayout(
                        edited,
                        desktop.width,
                        desktop.height,
                        density,
                        holder.committed,
                        reach,
                        saved,
                        shownStrip,
                        transient,
                    )
            }
        }
        // A desktop without a saved camera saves the one that fits its tiles, once.
        if (layout.viewportSaved) {
            viewportFitted = false
        } else if (!exiting && !viewportFitted) {
            if (desktop.width.toLong() * desktop.height > 0) {
                viewportFitted = true
                owner.setViewport(layout.baseCamera)
            }
        }
        return layout
    }

    private fun updateKeyboardRevealState(saved: SavedCollection, desktop: PixelRect) {
        val imeActive = keyboardOcclusion > 0 || holder.imeShown
        if (!imeActive || saved.fullscreenTileId != null) {
            holder.clearKeyboardCamera()
        }
        if (!imeActive) {
            cursorFollow.cancelKeyboardReveal()
        } else {
            if (saved.focusedTileId != lastKeyboardFocusedTile) {
                holder.allowKeyboardCamera()
            }
            if (
                keyboardOcclusion != lastKeyboardOcclusion ||
                    holder.imeShown != lastKeyboardImeShown ||
                    desktop.height != lastKeyboardDesktopHeight ||
                    saved.focusedTileId != lastKeyboardFocusedTile ||
                    saved.fullscreenTileId != lastKeyboardFullscreenTile
            ) {
                cursorFollow.revealForKeyboard()
            }
        }
        lastKeyboardOcclusion = keyboardOcclusion
        lastKeyboardImeShown = holder.imeShown
        lastKeyboardDesktopHeight = desktop.height
        lastKeyboardFocusedTile = saved.focusedTileId
        lastKeyboardFullscreenTile = saved.fullscreenTileId
    }

    private fun revealChosenTile(saved: SavedCollection) {
        // A tile chosen in the "+" picker is located once.
        owner.reveal.value
            ?.takeIf { id -> saved.tiles.any { it.id == id } }
            ?.let { id ->
                owner.revealHandled(id)
                locate(id)
            }
    }

    private fun spinnerStep(): Int =
        (android.os.SystemClock.uptimeMillis() % SPINNER_ROUND_MS *
                DesktopChromePainter.SPINNER_STEPS / SPINNER_ROUND_MS)
            .toInt()

    private fun planScene(
        desktop: PixelRect,
        layout: DesktopLayout,
        inputs: Map<String, TileInput>,
        exiting: Boolean,
        now: Long,
    ) =
        desktopScene(
            desktop,
            layout,
            inputs,
            exiting = exiting,
            covering = popups.covering,
            keyboardRequested = holder.keyboardRequested,
            density = density,
            // The pane edit's row is as tall as its buttons: 48 dp, or more with large text.
            editRow = paneEditor.rowHeight,
            fullscreenScales = owner.state.value.fullscreenScales,
            resizes = holder.resizes,
            pans = holder.pans,
            measure = ::cell,
            snap = if (preferences.wholePixelRows) geometry::wholePixelFont else { size -> size },
            moving = gesture != null,
            now = now,
            actionError = menus.error,
            workspaceError = owner.state.value.error,
            notificationsGranted = notificationsGranted,
            idle = owner.connections.value.phase == WorkspacePhase.IDLE,
            listening = accessibility.enabled,
            exploring = accessibility.exploring,
            linesForAll = preferences.terminalTextForAllAccessibility,
        )

    private fun frameLook(
        saved: SavedCollection,
        layout: DesktopLayout,
        next: DesktopScene,
        controllers: Map<String, TerminalController?>,
        inputs: Map<String, TileInput>,
        names: Map<String, TileNames>,
        spin: Int,
        flows: MutableList<Flow<*>>,
    ): DesktopLook {
        // What each tile's chrome shows besides the scene, and a pane edit's chrome.
        val looks = HashMap<String, TileLook>()
        for (shown in next.tiles.values) {
            val id = shown.tile.tile.id
            val controller = controllers[id]
            val input = inputs.getValue(id)
            // The program in the tile's pane that takes keys. The tile's chip shows the program's
            // label, and the program's plugin reads that pane's line.
            controller?.let { flows += it.programs.panes }
            val program = controller?.keysProgram()
            if (program == null) programLabels.remove(id) else programLabels[id] = program.label
            paneEditor.draw(shown, controller, flows)
            val title = names.getValue(id)
            val rated = controller?.takeIf { preferences.showFrameRateClasses }
            rated?.let { flows += it.outputRate }
            looks[id] =
                TileLook(
                    title.label,
                    title.host,
                    tileBarColor(shown.tile.tile, title.session, saved.sessionColors, catalog),
                    program,
                    input.switching,
                    input.state is TerminalUiState.Live,
                    controller != null && input.foreground,
                    controller?.windowSwitch?.value?.error,
                    // A resize in cells shows its grid as it goes.
                    holder.resizes[id]
                        ?.grid
                        ?.takeUnless { preferences.scaleTilesOnResize }
                        ?.let { "${it.columns}×${it.rows}" },
                    holder.notices[id],
                    rated != null,
                    rated?.outputRate?.value,
                )
        }
        // A claimed keyboard pull draws above every tile.
        val pull = edge?.takeIf { it.zone == EdgeZone.BOTTOM && it.gesture.claimed }?.gesture
        return DesktopLook(
            looks,
            spin,
            pull?.reveal?.roundToInt(),
            pull != null && pull.reveal >= KEYBOARD_PULL_DP * density / 2,
            selection.selected,
            paneEditor.overlay,
            gesture?.let { cameraMovePreview(layout.camera, it, density) }
                ?: TerminalGlPreview.NONE,
        )
    }

    private fun updateFrameTimers(next: DesktopScene, now: Long, scope: CoroutineScope) {
        // The spinner of a switching window turns a step at a time. The desktop draws again at each
        // step while a window switches and the app's window shows.
        if (!next.spinning || windowVisibility != VISIBLE) {
            spinner?.cancel()
            spinner = null
        } else if (spinner == null) {
            spinner = scope.launch {
                while (true) {
                    delay(SPINNER_ROUND_MS / DesktopChromePainter.SPINNER_STEPS)
                    schedule()
                }
            }
        }
        // A retrying tile's countdown draws again when its second changes. The timer runs only
        // while a countdown shows and the window is visible.
        val due = next.countdown.takeIf { windowVisibility == VISIBLE }
        if (due != countdownAt) {
            stopCountdown()
            countdownAt = due
            if (due != null)
                countdown = scope.launch {
                    delay(due - now)
                    countdown = null
                    countdownAt = null
                    schedule()
                }
        }
    }

    private fun showAlertsAndTrust(
        next: DesktopScene,
        layout: DesktopLayout,
        controllers: Map<String, TerminalController?>,
    ) {
        // The workspace's error and the notifications banner show above every tile. In fullscreen,
        // the renderer draws the error over the tile's bottom. Otherwise it joins the banner in the
        // alerts strip at the desktop's bottom, and the desktop shrinks above the strip.
        if (
            alerts.show(
                next.error.takeIf { layout.fullscreen == null },
                chrome.strings.notificationsOff.takeIf { next.notificationsOff },
                width - paddingLeft - paddingRight,
            )
        ) {
            keepAboveExtraKeys(alerts.extraKeysRoom)
        }
        // The scene's trust prompt asks for its decision in a dialog, which answers its tile's
        // terminal.
        popups.trust =
            next.trust?.let { (id, prompt) ->
                controllers[id]?.let {
                    TrustRequest(prompt, it::acceptHostKey, it::cancelHostKey)
                }
            }
    }

    private fun serveKeyboard(
        saved: SavedCollection,
        focusedController: TerminalController?,
        exiting: Boolean,
        flows: MutableList<Flow<*>>,
        scope: CoroutineScope,
    ) {
        keyboard.serve(
            saved.focusedTileId,
            focusedController,
            exiting,
            popups.covering,
            popups.over && !popups.drawer.open,
            scope,
        )
        // The row presses keys while the focused tile could take them and the drawer is closed.
        focusedController?.let { flows += it.paneEditMode }
        keyRow.show(
            extraKeyRows(saved),
            popups.covering,
            focusedController,
            holder.keyboardTarget != null && !popups.drawer.open,
            flows,
        )
        // With Keyboard suggestions on, a sticky modifier from the row makes the IME's next key a
        // plain one.
        gl.syncShortcutInput()
    }

    private fun activeKeyboardCamera(saved: SavedCollection): DesktopViewport? =
        if (holder.committed == null && saved.viewport != null) holder.keyboardCamera else null

    private fun updateRates(layout: DesktopLayout, desktop: PixelRect) {
        // Output rates follow what is watched (TileFrameRates). While a gesture moves the camera,
        // follow classes the tiles instead; while a tile drag auto-pans, throttle to 200 ms.
        if (gesture != null) return
        val policy = tileRates.policy(preferences.tileFrameRates)
        if (autoPanPosted || autoPanFlushing) {
            rates.throttled(
                android.os.SystemClock.uptimeMillis(),
                { rated(layout, null) },
                desktop.width,
                desktop.height,
                policy,
            )
        } else {
            rates.apply(rated(layout, null), desktop.width, desktop.height, policy)
        }
    }

    private fun prepareAccessibility(
        next: DesktopScene,
        layout: DesktopLayout,
        saved: SavedCollection,
        names: Map<String, TileNames>,
        terminals: Map<String, () -> DesktopTerminalFacts>,
        exiting: Boolean,
    ) {
        // The accessibility tree exists only while a service listens; one built without a listener
        // would go stale.
        tree =
            if (!accessibility.enabled) null
            else {
                {
                    // Fullscreen's Previous tile and Next tile act while its strip takes swipes.
                    val steps =
                        layout.fullscreen?.takeIf(::swipesAllowed)?.let {
                            (saved.navigationRequest(NavigationKind.TILE, -1) != null) to
                                (saved.navigationRequest(NavigationKind.TILE, 1) != null)
                        }
                    chrome.strings.desktopTree(
                        next,
                        painted,
                        names,
                        exiting,
                        steps,
                        terminals,
                        programLabels,
                        density,
                        keyboard = holder.keyboardPullable && !popups.drawer.open,
                        covered = popups.covering || popups.drawer.open,
                    )
                }
            }
    }

    /**
     * Updates the accessibility tree, schedules the announcement of the last lines of the pane that
     * takes keys, and focuses a jump's line if the tree shows it.
     */
    private fun updateTree() {
        val now = liveAt?.let { (key, terminal) -> key to terminal.lastLines() }
        if (now != livePending) {
            livePending = now
            liveJob?.cancel()
            // The lines are announced once they settle, and with no pane to follow, the
            // announcement clears at once. A
            // panel or another route ends it, and on return the lines are announced again once they
            // settle.
            if (now == null) liveTexts = emptyMap()
            else
                liveJob = scope?.launch {
                    delay(LIVE_SETTLE_MS)
                    liveTexts = mapOf(now)
                    accessibility.update(treeNow())
                }
        }
        accessibility.update(treeNow())
        focusLine?.let(accessibility::focus)
        focusLine = null
    }

    private fun treeNow() = tree?.invoke().orEmpty()

    /**
     * Rebuilds the accessibility tree [TREE_REFRESH_MS] after a terminal's output changes what its
     * lines say.
     */
    private fun refreshTree() {
        if (treeDue) return
        treeDue = true
        scope?.launch {
            delay(TREE_REFRESH_MS)
            treeDue = false
            updateTree()
        }
    }

    /**
     * The tiles of [layout] as watched under the [live] camera, or as laid out when [live] is null.
     */
    private fun rated(layout: DesktopLayout, live: DesktopViewport?): List<RatedTile> =
        layout.tiles.map { tile ->
            // Fullscreen's strip tiles count as watched whole wherever the strip has them.
            val rect =
                when {
                    layout.fullscreen != null -> PixelRect(0, 0, layout.width, layout.height)
                    live == null -> tile.rect
                    else -> tile.tile.bounds!!.desktopPixels(live, density)
                }
            RatedTile(
                owner.controller(tile.tile.id),
                rect,
                rect.width.toFloat() / (tile.tile.grid?.columns ?: DEFAULT_COLUMNS),
                tile.focused,
            )
        }

    override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider = accessibility

    override fun dispatchHoverEvent(event: MotionEvent): Boolean {
        // During touch exploration, a Compose popup over the desktop takes the hover where it shows
        // something.
        // Elsewhere the desktop's virtual nodes take it, as a host gives its virtual views the
        // hover first with
        // ExploreByTouchHelper.
        if (accessibility.exploring && popupsView.visibility == VISIBLE) {
            val inPopups =
                MotionEvent.obtain(event).apply {
                    offsetLocation(-popupsView.left.toFloat(), -popupsView.top.toFloat())
                }
            // A view's hover dispatch is protected, but its generic motion dispatch passes a
            // pointer's hover on to it.
            val taken = popupsView.dispatchGenericMotionEvent(inPopups)
            inPopups.recycle()
            if (taken) {
                // The popup's node takes the hover, so the desktop's hovered node gives it up.
                accessibility.endHover()
                return true
            }
        }
        return accessibility.hover(event, event.x - paddingLeft, event.y - paddingTop) ||
            super.dispatchHoverEvent(event)
    }

    /**
     * Runs an accessibility action on a terminal line: copies it, reads the last output aloud,
     * jumps to a prompt or output, or opens its link. Returns whether it acted.
     */
    private fun line(action: DesktopNodeAction.Line): Boolean {
        val terminal = renderer[PaneKey(action.tileId, action.pane)] ?: return false
        when (action.kind) {
            LineAction.COPY ->
                clipboard.copySelection(terminal.lineText(action.row, action.stamp) ?: return false)
            LineAction.READ_OUTPUT -> accessibility.announce(terminal.lastOutput() ?: return false)
            // Opens the line's first link, since one action label serves every line.
            LineAction.OPEN_LINK ->
                return popups.showLink(terminal.lineLinks(action.row, action.stamp).firstOrNull())
            else -> {
                val (row, stamp) =
                    terminal.jump(action.row, action.stamp, action.kind.forward, action.kind.output)
                        ?: return false
                focusLine = desktopLineKey(action.tileId, action.pane, row, stamp)
                schedule()
            }
        }
        return true
    }

    /** Runs an accessibility node's click or action, and returns whether it acted. */
    private fun nodeAction(action: DesktopNodeAction): Boolean {
        // A click can land after the workspace went and before the next frame empties the tree.
        if (owner.state.value.saved == null) return false
        when (action) {
            DesktopNodeAction.OpenDrawer -> popups.drawer.open = true
            DesktopNodeAction.ShowKeyboard -> softKeyboardRequested = true
            is DesktopNodeAction.Focus -> owner.focus(action.tileId)
            is DesktopNodeAction.Menu -> {
                val tile =
                    owner.state.value.saved?.tiles?.firstOrNull { it.id == action.tileId }
                        ?: return false
                openMenu(menus.menu(tile, painted.tiles[tile.id]?.chip ?: return false))
            }
            is DesktopNodeAction.Fullscreen ->
                owner.fullscreen(action.tileId.takeUnless { layout?.fullscreen == it })
            is DesktopNodeAction.Match -> match(action.tileId)
            is DesktopNodeAction.Step -> strip?.step(action.direction) ?: return false
            is DesktopNodeAction.Control -> tileAction(action.tileId, action.control)
            is DesktopNodeAction.Line -> return line(action)
        }
        schedule()
        return true
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        // The spinner of a switching window turns only while the window shows.
        schedule()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // Any touch on the shown desktop counts as activity for the energy readout. It also holds
        // the GL desktop at
        // 120 Hz and lets its output past the battery cap for a moment (TerminalFrameRateBoost).
        if (shown) {
            energy.userActivity()
            TerminalFrameRateBoost.markInteraction()
        }
        return super.dispatchTouchEvent(event)
    }

    private val preferences: SavedPreferences
        get() = owner.settings.state.value.preferences

    // Accessibility services act through the node provider, so the view needs no performClick.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (scope == null) return false.also { endTouch() }
        val state = owner.state.value
        val saved = state.saved
        val layout = layout
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            endTouch()
            // Only a shown desktop takes touches, and only on its own pixels, not on the system
            // bars' insets.
            if (!shown || released || saved == null || layout == null) return false
            val x = event.x - paddingLeft
            val y = event.y - paddingTop
            if (x < 0f || y < 0f || x >= layout.width || y >= layout.height) return false
            // Gestures work only while the workspace isn't exiting. The drawer's edge works during
            // an exit too, so the user can reach Retry Exit.
            touchFocus = saved.focusedTileId
            touchDownX = x
            touchDownY = y
            touchDownTime = event.downTime
            val active = !state.exiting
            val hit = hits(layout)(DesktopPointer(0, x, y))
            // A selection handle over the terminal takes the finger before the terminal and any
            // edge do.
            // The empty desktop's menu: a finger coming down elsewhere dismisses the target, and a
            // finger held still on the empty desktop or on the target opens the menu. Anything that
            // covers the desktop takes its touches first, but the focused tile's selection and
            // pane-edit bars leave the rest of the desktop to touch.
            val finger = active && event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
            menuTouch.down(x, y, finger, hit.target.tileId == null, touchFocus != null)
            endEdge()
            val grabbed =
                active && selection.grabHandle(event, x, y, hit, terminalTouch.target?.tileId)
            val doubleTap = DOUBLE_TAP_MIN_MILLIS..ViewConfiguration.getDoubleTapTimeout().toLong()
            val zoomTap =
                holder.consumeZoomTap(
                    x,
                    y,
                    event.downTime,
                    doubleTap,
                    ONE_FINGER_ZOOM_SLOP_DP * density,
                )
            val plainHit =
                hit.target.chrome !in FIRST_TOUCH_CHROME &&
                    !hit.button &&
                    !hit.chip &&
                    hit.control == null
            val desktopActive =
                finger &&
                    !popups.over &&
                    layout.fullscreen == null &&
                    paneEditor.active == null &&
                    !grabbed
            val tap2SurfaceEligible =
                hit.target.tileId == null ||
                    hit.target.chrome == DesktopChrome.TITLE ||
                    (!hit.covering &&
                        (touchFocus == null ||
                            (zoomTap?.unfocusedTileId != null &&
                                hit.target.tileId == zoomTap.unfocusedTileId)))
            val oneFingerZoom =
                if (zoomTap != null && desktopActive && plainHit && tap2SurfaceEligible) {
                    OneFingerZoom(
                        layout.width / 2f,
                        layout.height / 2f,
                        ONE_FINGER_ZOOM_DOUBLE_DP * density,
                    )
                } else null
            val tap1UnfocusedTile =
                hit.target.tileId?.takeIf {
                    hit.target.chrome == null && touchFocus == null && !hit.covering
                }
            touchDownZoomEligible =
                desktopActive &&
                    plainHit &&
                    (hit.target.tileId == null ||
                        hit.target.chrome == DesktopChrome.TITLE ||
                        tap1UnfocusedTile != null)
            touchDownUnfocusedTileId = if (touchDownZoomEligible) tap1UnfocusedTile else null
            if (active) touch = DesktopTouch(saved.focusedTileId, slop, oneFingerZoom)
            // Unless a handle took it or a selection is active, a finger's touch may start at an
            // edge. A grip or a pan mark takes its touch first, and then no edge claims it.
            if (
                !grabbed &&
                    selection.selected == null &&
                    event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
            ) {
                startEdge(x, y, layout, hit.target.chrome in FIRST_TOUCH_CHROME)
            }
            if (touch == null && edge == null) return false
        }
        if (edgeTouch(event)) {
            // The edge owns the touch, so whatever the terminal made of it ends.
            terminalTouch.endTouch()
            return true
        }
        val touch = touch ?: return edge != null
        if (saved == null || layout == null) return false.also { endTouch() }
        val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
        val lifted =
            when (event.actionMasked) {
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_POINTER_UP -> event.actionIndex
                else -> -1
            }
        if (
            event.actionMasked == MotionEvent.ACTION_DOWN ||
                event.actionMasked == MotionEvent.ACTION_POINTER_DOWN
        ) {
            fingers.down(event.getPointerId(event.actionIndex))
        }
        val all =
            (0 until event.pointerCount).map {
                DesktopPointer(
                    fingers.id(event.getPointerId(it)),
                    event.getX(it) - paddingLeft,
                    event.getY(it) - paddingTop,
                )
            }
        if (lifted >= 0) fingers.up(event.getPointerId(lifted))
        val pressed =
            if (cancelled) emptyList() else all.filterIndexed { index, _ -> index != lifted }
        val hitTest = hits(layout)
        val step = touch.observe(pressed, all, hitTest, cancelled)
        menuTouch.observe(step, all.size)
        if (selection.dragging) selection.dragHandle(event, step, paddingLeft, paddingTop)
        else
            terminalTouch.touch(
                event,
                touch,
                step,
                pressed,
                cancelled,
                layout.fullscreen,
                hitTest,
                all.first(),
            )
        paneEditor.touch(event, step, pressed, cancelled, hitTest)
        titleSwipe(event, step, all, pressed, cancelled, layout)
        if (step.decision.captureStarted) {
            // Moving the view ends a pane edit.
            paneEditor.end()
            // The camera moves on from where it shows, over the desktop rather than over
            // fullscreen. If a tile drag is being cancelled by capture, start from the pre-drag
            // camera rather than keeping the cancelled auto-pan shift.
            gesture =
                if (holder.dragCamera != null) {
                    activeKeyboardCamera(saved) ?: layout.baseCamera
                } else {
                    layout.camera
                }
            holder.suppressKeyboardCamera()
            cursorFollow.stop()
            reach = PixelRect(0, 0, layout.width, layout.height)
            if (layout.fullscreen != null) update()
        }
        step.move?.let { m ->
            gesture =
                gesture?.transformed(
                    m.panX / density,
                    m.panY / density,
                    m.centroidX / density,
                    m.centroidY / density,
                    m.zoom,
                )
        }
        step.drag?.let { drag(it, saved, layout) }
        if (!step.ended) {
            if (touch.capturing) follow(event.eventTime)
            return true
        }
        this.touch = null
        val menuOpened = menuTouch.finish(step, laidOut)
        if (!menuOpened && step.completed) {
            step.decision.focusTile?.let(owner::focus)
            if (step.clearsFocus) owner.clearFocus()
            step.button?.let { id -> owner.fullscreen(if (layout.fullscreen == id) null else id) }
            step.gripTap?.let { gripTapped(it, event) }
            step.panTap?.let { (id, edge) -> panTapped(id, edge) }
            step.menu?.let { id ->
                painted.tiles[id]?.chip?.let { anchor ->
                    saved.tiles
                        .firstOrNull { it.id == id }
                        ?.let { tile ->
                            openMenu(menus.menu(tile, anchor))
                        }
                }
            }
            step.control?.let { (id, control) -> tileAction(id, control) }
        }
        if (
            !menuOpened &&
                step.completed &&
                step.tap &&
                touchDownZoomEligible &&
                !popups.over &&
                event.eventTime - touchDownTime < ViewConfiguration.getLongPressTimeout()
        ) {
            holder.recordZoomTap(touchDownX, touchDownY, event.eventTime, touchDownUnfocusedTileId)
        } else {
            holder.clearZoomTap()
        }
        // Any other touch cancels a pending double tap on a grip.
        if (step.gripTap == null || !step.completed) holder.endGripTap()
        val live = gesture
        if (live != null && step.completed) {
            commit(live)
        } else if (live != null) {
            endTouch()
            update()
        }
        return true
    }

    /**
     * Returns a function that finds what a finger is on, under the camera that the desktop shows.
     */
    private fun hits(layout: DesktopLayout): (DesktopPointer) -> DesktopHit {
        val shown = gesture ?: layout.camera
        val fullscreen = layout.fullscreen
        // Fullscreen shows one tile over the whole desktop, without a grip. Only the focused tile
        // has a grip and marks,
        // judged by the focus the touch began with, as the touch's gate judges it.
        val focused = touchFocus
        val rects =
            fullscreen?.let { listOf(it to PixelRect(0, 0, layout.width, layout.height)) }
                ?: layout.tiles.map { it.tile.id to it.tile.bounds!!.desktopPixels(shown, density) }
        val scale = titleBarScale(shown.zoom, fullscreen != null)
        // The chips, controls, and notices where they were drawn, used only while no gesture moves
        // the camera off the layout and no selection handle owns the touch.
        val drawn = painted.tiles.takeIf { gesture == null && !selection.dragging }.orEmpty()
        // Marks and the resize grip take no finger while a selection handle has the touch, which
        // came first, even over either control.
        val marks = scene.value.tiles.takeIf { gesture == null && !selection.dragging }.orEmpty()
        val bar = TITLE_BAR_DP * density * scale
        val button = FULLSCREEN_BUTTON_DP * density * scale
        val grip = if (fullscreen == null && !selection.dragging) GRIP_TOUCH_DP * density else 0f
        return { p ->
            val rawTarget = desktopTarget(rects, p.x, p.y, bar, grip, focused)
            val rect = rects.lastOrNull { it.first == rawTarget.tileId }?.second
            val title = rawTarget.chrome == DesktopChrome.TITLE && rect != null
            val chip = drawn[rawTarget.tileId]?.chip
            // In the tile's body, a finger may be on a control or on a notice over the terminal.
            // A visible control in the content area takes the tap before the focused resize grip.
            val inContent = rawTarget.tileId?.takeIf { rawTarget.chrome != DesktopChrome.TITLE }
            val inBody = inContent?.let { drawn[it] }
            val control = inBody?.controls?.lastOrNull { it.first.contains(p.x, p.y) }?.second
            val target =
                if (control != null && rawTarget.chrome == DesktopChrome.GRIP) {
                    rawTarget.beneathMark()
                } else {
                    rawTarget
                }
            val body = target.tileId?.takeIf { target.chrome == null }
            val covering =
                control != null ||
                    (body != null && inBody?.covers?.any { it.contains(p.x, p.y) } == true)
            // A mark of the focused tile's clipped grid, unless a control or a notice lies over it.
            val mark =
                body
                    ?.takeUnless { covering || it != focused }
                    ?.let { marks[it]?.marks }
                    ?.lastOrNull { it.first.contains(p.x, p.y) }
                    ?.second
            if (mark != null) {
                DesktopHit(DesktopTarget(body, DesktopChrome.PAN), edge = mark)
            } else {
                DesktopHit(
                    target,
                    title && p.x >= rect.left + rect.width - button,
                    title && chip?.contains(p.x, p.y) == true,
                    control,
                    covering,
                )
            }
        }
    }

    /**
     * Shows the camera of a gesture in progress as a preview of the layout, and classes the tiles'
     * frame rates for it. Once the camera shows beyond what the layout reaches, the desktop lays
     * out again, and [show] extends the reach.
     */
    private fun follow(now: Long) {
        val before = layout ?: return
        val live = gesture ?: return
        val shows = previewedArea(before.camera, live, before.width, before.height, density)
        if ((reach ?: PixelRect(0, 0, before.width, before.height)).holds(shows)) {
            gl.setPreview(cameraMovePreview(before.camera, live, density))
        } else {
            update()
        }
        // Laying out may have ended the touch (an exit).
        if (touch == null || gesture == null) return
        val layout = layout ?: return
        // A moving camera changes what is watched, so the tiles are classed at most every 200 ms,
        // and once more when
        // the camera rests under a finger.
        val policy = tileRates.policy(preferences.tileFrameRates)
        restingClass?.cancel()
        restingClass = null
        if (!rates.throttled(now, { rated(layout, live) }, layout.width, layout.height, policy)) {
            restingClass = scope?.launch {
                delay(FrameRateClassifier.THROTTLE_MS)
                rates.apply(rated(layout, live), layout.width, layout.height, policy)
            }
        }
    }

    private fun typed() {
        if (touch == null) cursorFollow.typed()
    }

    /**
     * Commits a gesture's camera, laid out at once in one frame without a preview, and shows it
     * until it's saved.
     */
    private fun commit(viewport: DesktopViewport) {
        val edit = holder.commitCamera(viewport)
        endTouch()
        update()
        scope?.launch {
            owner.setViewport(viewport, true).await()
            if (holder.cameraSaved(edit)) schedule()
        }
    }

    /** Runs a tap on [control] in [tileId]'s body or notices. */
    private fun tileAction(tileId: String, control: TileControl) {
        val controller = owner.controller(tileId)
        val tile = owner.state.value.saved!!.tiles.firstOrNull { it.id == tileId } ?: return
        when (control.action) {
            TileAction.RESUME -> owner.resume()
            TileAction.CHOOSE_SESSION -> menus.chooseTarget(tileId)
            TileAction.HOST_SETTINGS -> routesHost.hostSettings(tile.hostId)
            TileAction.SIGN_IN ->
                controller?.let { it.signIns.value[it.signInHost] }?.let(popups.openLink)
            TileAction.RETRY -> controller?.retry()
            TileAction.CONTINUE_OUTPUT -> controller?.continuePane()
            TileAction.EXIT_TMUX_MODE -> controller?.exitPaneMode()
            TileAction.RETRY_SIZING -> controller?.retryGrid()
            TileAction.LIVE ->
                renderer[PaneKey(tileId, control.pane!!)]?.scrollController?.scrollToBottom()
            TileAction.CLOSE -> owner.closeTile(tileId)
            TileAction.HIDE_OVERLAY ->
                controller?.state?.value?.staleEpochMillis()?.let {
                    holder.dismissOverlay(tileId, it)
                }
            TileAction.SHOW_OVERLAY -> holder.showOverlay(tileId)
        }
        schedule()
    }

    /**
     * Focuses [tileId], then saves the desktop's camera on it at the zoom that fits it whole on the
     * desktop.
     */
    private fun locate(tileId: String) {
        val width = laidOut.width / density
        val height = withFocusedRow(laidOut.height, tileId) / density
        // Its callers, such as the drawer, Connections, and a reveal as the desktop lays out, run
        // only while the view
        // is attached.
        scope!!.launch {
            if (!owner.focus(tileId).await()) return@launch
            // The saved collection exists, since the focus succeeded, but the tile may have gone
            // meanwhile.
            val tile =
                owner.state.value.saved!!.withTileBounds().tiles.firstOrNull { it.id == tileId }
                    ?: return@launch
            val bounds = tile.bounds!!
            owner.setViewport(
                DesktopViewport(
                    bounds.x,
                    bounds.y,
                    DesktopViewport.fit(listOf(bounds), width, height).zoom,
                ),
                true,
            )
        }
    }

    /**
     * Pans a clipped grid as its mark is dragged. The grid follows the finger a whole cell at a
     * time, over the area its drag began on. A drag whose grid went away meanwhile pans nothing.
     */
    private fun pan(step: DesktopDragStep) {
        if (step.started) cursorFollow.stop()
        val tile = scene.value.tiles[step.tileId]
        if (step.started) {
            panDrag = tile?.takeIf { it.pan != null }?.panes?.area?.let(::GridPanDrag)
        } else if (tile?.pan == null) {
            panDrag = null
            return
        }
        val drag = panDrag ?: return
        if (step.ended || step.cancelled) panDrag = null
        holder.setPan(step.tileId, drag.move(holder.pan(step.tileId), step.dx, step.dy))
        schedule()
    }

    /**
     * Pans a clipped grid by half its shown cells toward a tapped [edge] mark, over the area the
     * scene holds.
     */
    private fun panTapped(id: String, edge: ClipEdge) {
        val area = scene.value.tiles[id]?.takeIf { it.pan != null }?.panes?.area ?: return
        cursorFollow.stop()
        holder.setPan(id, holder.pan(id).jump(edge, area.shown, area.limit))
        schedule()
    }

    /** Dispatches a hardware shortcut before a child view takes the key. */
    fun shortcut(event: KeyEvent): Boolean = bindings.shortcut(event, shown)

    /**
     * Moves a tile by its focused title or resizes it by its grip: previews the drag, then saves it
     * once. A drag on a pan mark pans the grid instead ([pan]).
     */
    private fun drag(step: DesktopDragStep, saved: SavedCollection, layout: DesktopLayout) {
        if (step.pan) return pan(step)
        val id = step.tileId
        if (step.started) {
            val tile = layout.tiles.firstOrNull { it.tile.id == id }?.tile ?: return
            val controller = owner.controller(id)
            // No drag starts in fullscreen or while a resize awaits its save, nor, for a resize,
            // while the terminal can't take a new grid.
            val awaits = id in holder.previewed
            if (layout.fullscreen != null || (awaits && id in holder.resizes)) return
            val scale = preferences.scaleTilesOnResize
            if (step.resize && (awaits || !resizeReady(scale, controller))) return
            // A resize in cells measures the terminal it starts from.
            val metrics = metrics(id)?.takeIf { it.grid == controller?.frame?.value?.grid }
            if (step.resize && !scale && metrics == null) return
            val camera = layout.camera
            cursorFollow.stop()
            stopAutoPan()
            dragAutoPan =
                if (step.resize) null
                else
                    TileDragAutoPan(
                        touchDownX,
                        touchDownY,
                        layout.width.toFloat(),
                        layout.height.toFloat(),
                        density,
                    )
            tileDrag =
                TileDrag(
                    tile,
                    step.resize,
                    holder.startTileEdit(),
                    camera.zoom,
                    metrics,
                    scale,
                    if (step.resize || !preferences.snapTilesOnMove) null
                    else
                        DesktopMoveSnap(
                            layout.width / density,
                            withFocusedRow(layout.height, id) / density,
                            layout.tiles.filter { it.tile.id != id }.map { it.tile.bounds!! },
                        ),
                )
            owner.focus(id)
        }
        val drag = tileDrag?.takeIf { it.tile.id == id } ?: return
        // A drag lasts only while it could start: fullscreen, a closed tile, or a terminal that
        // can't take a resize now cancels it.
        val refused =
            layout.fullscreen != null ||
                layout.tiles.none { it.tile.id == id } ||
                (drag.resize && !resizeReady(drag.scale, owner.controller(id)))
        when {
            step.cancelled || refused -> {
                val hadDragCamera = holder.dragCamera != null
                clearTileDrag()
                holder.cancelTileDrag(id, drag.resize)
                // Flush synchronously when rolling back an auto-panned camera so any subsequent
                // pointer-down in the same frame sees the restored pre-drag camera.
                if (hadDragCamera) update() else schedule()
            }
            step.ended -> {
                clearTileDrag()
                commitTile(drag)
            }
            else -> {
                val autoPan = dragAutoPan
                val active =
                    autoPan?.updatePointer(
                        step.x,
                        step.y,
                        layout.width.toFloat(),
                        layout.height.toFloat(),
                    ) == true
                val camera = holder.dragCamera ?: layout.camera
                val preview =
                    drag.move(
                        step.dx,
                        step.dy,
                        density,
                        camera,
                        snapX = autoPan == null || autoPan.vx == 0f,
                        snapY = autoPan == null || autoPan.vy == 0f,
                    )
                holder.dragTile(id, preview.bounds, preview.tile)
                if (active) startAutoPan() else stopAutoPan()
                schedule()
            }
        }
    }

    private fun clearTileDrag() {
        stopAutoPan()
        dragAutoPan = null
        tileDrag = null
    }

    private fun startAutoPan() {
        if (autoPanPosted) return
        autoPanPosted = true
        autoPanLastFrameNanos = -1L
        Choreographer.getInstance().postFrameCallback(autoPanFrame)
    }

    private fun stopAutoPan() {
        if (autoPanPosted) {
            Choreographer.getInstance().removeFrameCallback(autoPanFrame)
            autoPanPosted = false
        }
        autoPanLastFrameNanos = -1L
    }

    private fun activeAutoPanLayout(drag: TileDrag, autoPan: TileDragAutoPan): DesktopLayout? {
        val current = layout
        if (current == null || tileDrag !== drag || !shown || popups.open) return null
        return current.takeIf { autoPan.refresh(it.width.toFloat(), it.height.toFloat()) }
    }

    private fun stepAutoPan(frameTimeNanos: Long) {
        val drag = tileDrag
        val autoPan = dragAutoPan
        val currentLayout = drag?.let { d -> autoPan?.let { a -> activeAutoPanLayout(d, a) } }
        if (currentLayout == null) {
            stopAutoPan()
            schedule()
            return
        }
        val activeDrag = drag
        val activeAutoPan = autoPan!!
        val previous = autoPanLastFrameNanos
        if (previous < 0L) {
            autoPanLastFrameNanos = frameTimeNanos
        } else {
            val dtSeconds = (frameTimeNanos - previous) / 1e9f
            val currentCamera = holder.dragCamera ?: currentLayout.camera
            val worldDx = activeAutoPan.worldDx(dtSeconds, currentCamera.zoom)
            val worldDy = activeAutoPan.worldDy(dtSeconds, currentCamera.zoom)
            val step =
                activeDrag.autoPan(
                    worldDx,
                    worldDy,
                    currentCamera,
                    snapX = activeAutoPan.vx == 0f,
                    snapY = activeAutoPan.vy == 0f,
                )
            if (step == null) {
                if (activeDrag.autoPanPinned(worldDx, worldDy)) {
                    stopAutoPan()
                    schedule()
                    return
                }
            } else {
                autoPanLastFrameNanos = frameTimeNanos
                holder.setDragCamera(step.camera)
                holder.dragTile(activeDrag.tile.id, step.bounds, null)
                energy.userActivity()
                TerminalFrameRateBoost.markInteraction()
                autoPanFlushing = true
                try {
                    update()
                } finally {
                    autoPanFlushing = false
                }
                if (activeAutoPanLayout(activeDrag, activeAutoPan) == null) {
                    stopAutoPan()
                    schedule()
                    return
                }
            }
        }
        autoPanPosted = true
        Choreographer.getInstance().postFrameCallback(autoPanFrame)
    }

    /**
     * Starts watching a touch at the desktop's left edge while the drawer is closed, or at its
     * bottom edge while the keyboard could open. The touch may become the drawer's or the
     * keyboard's pull, which peeks once the finger is held still. A [vetoed] touch, which a grip or
     * a pan mark took first, never becomes one.
     */
    private fun startEdge(x: Float, y: Float, layout: DesktopLayout, vetoed: Boolean) {
        endEdge()
        val pull =
            EdgePull.at(
                x,
                y,
                layout.width.toFloat(),
                layout.height.toFloat(),
                density,
                slop,
                left = !popups.drawer.open,
                // An open drawer takes every touch, so the pull needn't check it.
                bottom = holder.keyboardPullable,
            ) ?: return
        if (vetoed) pull.veto()
        edge = pull
        // A new touch or the edge's end cancels the hold.
        edgePeek =
            scope!!.launch {
                delay(DRAWER_PEEK_MILLIS)
                // The edge owns the touch from here. The desktop's touch waits, and takes it back
                // if another finger comes.
                if (pull.peek(DRAWER_PEEK_DP * density)) {
                    // Whatever the terminal made of the touch ends, so a hold never presses the
                    // program's mouse. The menu's hold and target end too. Only a peek claims an
                    // edge that opens something.
                    touch?.disarmOneFingerZoom()
                    terminalTouch.endTouch()
                    menuTouch.cancelHold()
                    menuTouch.dismiss()
                    follow(pull)
                    schedule()
                }
            }
    }

    /**
     * Makes the drawer follow its edge's claim and reveal. The keyboard pull draws on the GL
     * surface instead.
     */
    private fun follow(pull: EdgePull) {
        if (pull.zone != EdgeZone.LEFT) return
        popups.drawer.reveal = pull.gesture.reveal
        popups.drawer.claimed = pull.gesture.claimed
    }

    /** Handles the edge's part of [event]. Returns true once the edge owns the touch. */
    private fun edgeTouch(event: MotionEvent): Boolean {
        val pull = edge ?: return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) return false
        val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
        val lifted = event.actionMasked == MotionEvent.ACTION_UP || cancelled
        val pointers =
            if (lifted) 0
            else
                event.pointerCount -
                    if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) 1 else 0
        val x = event.getX(0) - paddingLeft
        val y = event.getY(0) - paddingTop
        when (val step = pull.move(x, y, pointers, cancelled)) {
            is EdgeStep.Lift -> {
                if (pull.zone == EdgeZone.LEFT) step.open?.let { popups.drawer.open = it }
                // A pull whose target went away meanwhile (focus cleared) opens nothing.
                else if (step.open == true && holder.keyboardTarget != null)
                    holder.keyboardRequested = true
                endEdge()
                if (step.owned) {
                    // The touch was the edge's, so the desktop's touch makes nothing of it.
                    touch = null
                    schedule()
                }
                return step.owned
            }
            is EdgeStep.HandBack -> {
                endEdge()
                if (step.owned) schedule()
                return false
            }
            is EdgeStep.Follow -> {
                follow(pull)
                if (step.owns) schedule()
                return step.owns
            }
        }
    }

    private fun endEdge() {
        edgePeek?.cancel()
        edgePeek = null
        if (edge?.zone == EdgeZone.LEFT) popups.drawer.claimed = false
        edge = null
    }

    /**
     * Handles a tap on a grip. A second tap soon after the first, a double tap, matches another
     * tmux client's size.
     */
    private fun gripTapped(tileId: String, event: MotionEvent) {
        // A double tap as Compose detects one: the second down within the timeout of the first up,
        // and not a 40 ms bounce.
        val doubleTap = DOUBLE_TAP_MIN_MILLIS..ViewConfiguration.getDoubleTapTimeout().toLong()
        if (holder.gripTapped(tileId, event.downTime, event.eventTime, doubleTap)) match(tileId)
    }

    /**
     * Matches another tmux client's size for a double-tapped grip, one lookup at a time per tile;
     * another double tap meanwhile leaves the first lookup to finish. The result shows as the
     * grip's notice for a few seconds.
     */
    private fun match(tileId: String) {
        val scope = scope ?: return
        val finding = resources.getString(R.string.desktop_finding_other_tmux_clients)
        if (!holder.startMatch(tileId, finding)) return
        schedule()
        scope.launch {
            val result =
                try {
                    matchClientSize(tileId)
                } finally {
                    holder.matchEnded(tileId)
                }
            holder.showNotice(tileId, result)
            schedule()
            delay(GRIP_NOTICE_MILLIS)
            if (holder.noticeShown(tileId, result)) schedule()
        }
    }

    /**
     * Applies the next other client's size to a tile as its grip would, and returns the grip's
     * notice. In Scale content, the bounds stay and the text refits; otherwise the tile takes whole
     * cells at the current text size. The lookup is a round trip, so the bounds, zoom, mode, and
     * render metrics are read once it returns, and a tile shown fullscreen meanwhile keeps its
     * temporary fit. Only an applied match moves the cycle on.
     */
    private suspend fun matchClientSize(tileId: String): String {
        // A disconnected tile has nothing to match, and the edit refuses a grid that changes
        // meanwhile.
        val grid =
            owner.controller(tileId)?.frame?.value?.grid
                ?: return resources.getString(R.string.desktop_client_size_offline)
        val (host, clients) =
            try {
                owner.clientSizes(tileId)
            } catch (failure: SessionListFailure) {
                return failure.message!!
            }
        val (client, index) =
            holder.clientSizes.peek(tileId, clients)
                ?: return resources.getString(R.string.desktop_no_other_clients, host)
        val target = TerminalGrid(client.columns, client.rows)
        val saved = owner.state.value.saved!!.withTileBounds()
        if (saved.fullscreenTileId == tileId)
            return resources.getString(R.string.desktop_match_went_fullscreen)
        val start =
            holder.bounds(tileId)
                ?: saved.tiles.firstOrNull { it.id == tileId }?.bounds
                ?: return resources.getString(R.string.desktop_that_tile_was_closed)
        val zoom = layout?.camera?.zoom ?: 1f
        val matched =
            if (preferences.scaleTilesOnResize)
                owner.scaleTileGrid(tileId, start, grid, target).await()
            else
                (shownResize(start, target, metrics(tileId), grid, density * zoom)
                        ?: return resources.getString(R.string.desktop_show_this_tile_first))
                    .let { owner.resizeTile(tileId, start, it.bounds, it, grid).await() }
        if (!matched) return resources.getString(R.string.desktop_could_not_match, client.name)
        holder.clientSizes.advance()
        return resources.getString(
            R.string.desktop_matched,
            client.name,
            index + 1,
            clients.size,
            client.columns,
            client.rows,
        )
    }

    /**
     * Whether [controller]'s terminal can take a resize now ([resizeAdmitted]); in Scale content,
     * nearly always.
     */
    private fun resizeReady(scale: Boolean, controller: TerminalController?): Boolean =
        if (controller == null) {
            resizeAdmitted(
                scale,
                live = false,
                gridPending = false,
                paneEditing = false,
                switching = false,
            )
        } else {
            resizeAdmitted(
                scale,
                controller.state.value is TerminalUiState.Live,
                controller.gridUpdate.value.pending,
                controller.paneEditMode.value != PaneEditMode.NONE ||
                    controller.paneEditUpdate.value.pending,
                controller.windowSwitch.value.pending,
            )
        }

    /**
     * Saves a finished drag, and shows the tile where it ended until the save lands or a newer edit
     * replaces it.
     */
    private fun commitTile(drag: TileDrag) {
        val id = drag.tile.id
        val changed = holder.finishTileDrag(id, drag.edit) ?: return
        val panned = if (drag.resize) null else holder.dragCamera
        val cameraEdit = panned?.let {
            holder.suppressKeyboardCamera()
            holder.commitCamera(it)
        }
        // A manual size starts the next double tap from the first client.
        if (drag.resize) holder.clientSizes.forget()
        schedule()
        scope?.launch {
            if (drag.resize)
                owner
                    .resizeTile(id, drag.tile.bounds!!, changed, drag.result, drag.metrics?.grid)
                    .await()
            else owner.setBounds(id, changed, panned).await()
            val saved =
                holder.tileSaved(id, drag.edit) or
                    (cameraEdit != null && holder.cameraSaved(cameraEdit))
            if (saved) schedule()
        }
    }

    private fun endTouch() {
        selection.endHandleDrag()
        terminalTouch.endTouch()
        menuTouch.cancelHold()
        // A swipe on the fullscreen tile's title that's cut off settles back.
        if (titleSwipe?.claimed == true) strip?.swipe(0f, 3)
        endTitleSwipe()
        val activeDrag = tileDrag
        clearTileDrag()
        activeDrag?.let { holder.cancelTileDrag(it.tile.id, it.resize) }
        touch = null
        gesture = null
        reach = null
        restingClass?.cancel()
        restingClass = null
    }

    /**
     * Opens a tile's menu, showing the popups' view first, because Compose places a dropdown where
     * its anchor lays out, and a hidden view never lays out.
     */
    private fun openMenu(menu: TileMenuAt) {
        popupsView.visibility = VISIBLE
        popups.menu = menu
    }

    /** Keeps popupsView above the IME without resizing underneath an open tile menu popup. */
    private fun syncPopupsMargin() {
        if (popups.menu != null) return
        val panels = popupsView.layoutParams as LayoutParams
        if (panels.bottomMargin != keyboardOcclusion) {
            panels.bottomMargin = keyboardOcclusion
            popupsView.layoutParams = panels
        }
    }

    /**
     * Updates API 29+ system back-gesture exclusion rects around active selection handles near the
     * screen edges, diffing against the last applied list so unchanged frames skip platform updates
     * and idle frames allocate nothing.
     */
    private fun updateGestureExclusion(handles: Pair<PixelRect?, PixelRect?>?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val next =
            if (handles == null) emptyList()
            else
                selectionGestureExclusionRects(
                    handles,
                    paddingLeft,
                    paddingTop,
                    width,
                    height,
                    density,
                )
        if (next == gestureExclusion) return
        gestureExclusion = next
        ViewCompat.setSystemGestureExclusionRects(
            this,
            next.map { Rect(it.left, it.top, it.left + it.width, it.top + it.height) },
        )
    }

    private fun extraKeyRows(saved: SavedCollection?): Int =
        keyRow.rows(
            saved,
            shown,
            popups.covering,
            width - paddingLeft - paddingRight,
            height - paddingTop - paddingBottom - keyboardOcclusion - alerts.stripHeight,
            reach,
        )

    private fun extraKeysHeight(saved: SavedCollection?): Int = keyRow.height(extraKeyRows(saved))

    /**
     * Returns the desktop's current [height] as it would be once [tileId] is focused, as a Locate
     * or a title bar's drag is about to do: the extra-keys row takes its room then.
     */
    private fun withFocusedRow(height: Int, tileId: String): Int {
        val saved = owner.state.value.saved!!.copy(focusedTileId = tileId)
        return height + alerts.extraKeysRoom - extraKeysHeight(saved)
    }

    /** Schedules a frame when the keyboard rows or the alerts need a different desktop height. */
    private fun keepAboveExtraKeys(height: Int) {
        alerts.reserve(height, keyboardOcclusion)
        if (
            laidOut.height != alerts.desktopHeight(laidOutSurface.second, keyboardOcclusion, height)
        )
            schedule()
    }

    /**
     * Scales the fullscreen tile's temporary text by a pinch on its terminal, on release, from a
     * quarter to four times. On the desktop, the camera takes a pinch instead.
     */
    private fun pinch(scale: Float, phase: Int) {
        val fullscreen = layout?.fullscreen ?: return
        if (phase == 2) owner.scaleFullscreen(fullscreen, scale)
    }

    /**
     * Whether [fullscreen]'s swipes may move it now: one navigation at a time, and not while its
     * panes are edited.
     */
    private fun swipesAllowed(fullscreen: String) =
        navigation?.pending != true &&
            owner.controller(fullscreen)?.paneEditMode?.value.let {
                it == null || it == PaneEditMode.NONE
            }

    /**
     * Keeps fullscreen's strip while [fullscreen] is shown, following the saved tile at rest; ends
     * it otherwise.
     */
    private fun stripFor(fullscreen: String?, width: Int) {
        if (fullscreen == null) {
            strip?.cancel()
            strip = null
            return
        }
        val current =
            strip
                ?: FullscreenStrip(
                        fullscreen,
                        scope!!,
                        swipeThreshold(density, slop),
                        TILE_FLING_DP_PER_SECOND * density,
                        { owner.state.value.saved!!.fullscreenTileId },
                        { id, direction ->
                            owner.state.value.saved!!.fullscreenNeighbour(id, direction)
                        },
                        { anchor, direction ->
                            stripNavigation()
                                .go(owner.state.value.saved!!.stripCommit(anchor, direction))
                        },
                        ::schedule,
                        ::slideStrip,
                    )
                    .also { strip = it }
        current.width = width.toFloat()
        current.follow(fullscreen)
    }

    private fun stripNavigation() =
        navigation ?: StripNavigation(owner, scope!!).also { navigation = it }

    /**
     * Slides the strip from [from] to [to] on an unbouncing spring ([stripSpring]), timed by the
     * display's frames. Each frame lays out the position the strip reaches, until it rests at its
     * goal.
     */
    private suspend fun slideStrip(
        from: Float,
        to: Float,
        velocity: Float,
        onValue: (Float) -> Unit,
    ) {
        var start = -1L
        while (true) {
            val now = suspendCancellableCoroutine { next ->
                val frame = Choreographer.FrameCallback { next.resume(it) }
                Choreographer.getInstance().postFrameCallback(frame)
                next.invokeOnCancellation { Choreographer.getInstance().removeFrameCallback(frame) }
            }
            if (start < 0) start = now
            val (x, v) = stripSpring(from, to, velocity, (now - start) / 1e9f)
            val rest = stripRests(x - to, v)
            onValue(if (rest) to else x)
            if (updatePosted) {
                removeCallbacks(update)
                update.run()
            }
            if (rest) return
        }
    }

    /**
     * Handles a one-finger swipe on the fullscreen tile's title. Horizontal motion past the slop
     * claims it and drags the strip. Another finger, or the desktop taking the touch, ends it
     * unsettled.
     */
    private fun titleSwipe(
        event: MotionEvent,
        step: DesktopTouchStep,
        all: List<DesktopPointer>,
        pressed: List<DesktopPointer>,
        cancelled: Boolean,
        layout: DesktopLayout,
    ) {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val fullscreen = layout.fullscreen ?: return
            val first = pressed.first()
            if (
                hits(layout)(first).target != DesktopTarget(fullscreen, DesktopChrome.TITLE) ||
                    !swipesAllowed(fullscreen)
            )
                return
            titleSwipe = TitleSwipe(first, slop)
            titleSwipePointer = event.getPointerId(0)
            swipeVelocity = VelocityTracker.obtain()
        }
        val swipe = titleSwipe ?: return
        val tracker = swipeVelocity!!
        tracker.addMovement(event)
        val moved = swipe.move(all, pressed, step.ended, cancelled)
        // The strip is gone if fullscreen ended under the swipe (as the desktop's capture ends it).
        val strip = strip
        moved.drag?.let { strip?.swipe(it, moved.phase) }
        when (moved.end ?: return) {
            TitleSwipeEnd.LIFT -> {}
            TitleSwipeEnd.SETTLE -> {
                tracker.computeCurrentVelocity(1000)
                strip?.swipe(tracker.getXVelocity(titleSwipePointer), 2)
            }
            TitleSwipeEnd.BACK -> strip?.swipe(0f, 3)
        }
        endTitleSwipe()
    }

    private fun endTitleSwipe() {
        titleSwipe = null
        swipeVelocity?.recycle()
        swipeVelocity = null
    }

    private fun cell(fontPixels: Float) =
        geometry.cellWidth(fontPixels) to geometry.cellHeight(fontPixels)

    /** The render metrics that a resize of [tileId] starts from, while the tile shows. */
    private fun metrics(tileId: String) = scene.value.tiles[tileId]?.metrics

    private fun stopCountdown() {
        countdown?.cancel()
        countdown = null
        countdownAt = null
    }

    private fun hideAll() {
        endTouch()
        holder.clearZoomTap()
        spinner?.cancel()
        spinner = null
        stopCountdown()
        tree = null
        accessibility.update(emptyList())
        // Nothing is left to announce or focus, and whatever shows next starts afresh.
        liveJob?.cancel()
        livePending = null
        liveTexts = emptyMap()
        focusLine = null
        treeDue = false
        paneEditor.hide()
        selection.hide()
        updateGestureExclusion(null)
        terminalTouch.hide()
        endEdge()
        laidOutScene.value = DesktopScene(laidOut)
        cursorFollow.hide()
        holder.clearKeyboardCamera()
        lastKeyboardOcclusion = 0
        lastKeyboardImeShown = false
        lastKeyboardDesktopHeight = 0
        lastKeyboardFocusedTile = null
        lastKeyboardFullscreenTile = null
        keyboard.clearTarget()
        keyRow.hide(extraKeysHeight(owner.state.value.saved))
        renderer.dismissAll()
        presentation.hideAll()
        if (!released) renderer.clear()
    }

    /**
     * Watches exactly [flows], with their jobs in [watching]. Any of them changing calls [changed],
     * which by default rebuilds the desktop on the next frame.
     */
    private fun watch(
        scope: CoroutineScope,
        flows: List<Flow<*>>,
        watching: IdentityHashMap<Flow<*>, Job> = this.watching,
        changed: () -> Unit = ::schedule,
    ) {
        val wanted = IdentityHashMap<Flow<*>, Unit>().apply { flows.forEach { put(it, Unit) } }
        val iterator = watching.entries.iterator()
        while (iterator.hasNext()) {
            val (flow, job) = iterator.next()
            if (flow !in wanted) {
                job.cancel()
                iterator.remove()
            }
        }
        for (flow in wanted.keys) if (flow !in watching)
            watching[flow] = scope.launch { flow.collect { changed() } }
    }

    private companion object {
        /** A tile's columns before it has a grid. */
        const val DEFAULT_COLUMNS = 80

        /** How long a grip's notice shows unless replaced. */
        const val GRIP_NOTICE_MILLIS = 4_000L

        /** The menu target's touch radius, beyond its drawn ring. */
        const val MENU_TARGET_DP = 36f
        /** How long the spinner of a switching window takes to turn once, as Material's does. */
        const val SPINNER_ROUND_MS = 1333L
        /**
         * How long the last lines of the pane that takes keys must settle before they're announced.
         */
        const val LIVE_SETTLE_MS = 300L
        /** How soon the accessibility tree follows a terminal's output. */
        const val TREE_REFRESH_MS = 100L
    }
}
