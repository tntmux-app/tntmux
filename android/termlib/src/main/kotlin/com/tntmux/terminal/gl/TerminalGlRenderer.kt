package com.tntmux.terminal.gl

import android.graphics.PixelFormat
import android.graphics.Typeface
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import com.tntmux.terminal.termlib.TerminalBreadcrumb
import com.tntmux.terminal.termlib.TerminalDiagnostics
import com.tntmux.terminal.termlib.TerminalRenderTotals
import com.tntmux.terminal.termlib.TerminalWarning
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.connectbot.terminal.TerminalEmulatorImpl
import org.connectbot.terminal.TerminalFrameTrace
import org.connectbot.terminal.TerminalSnapshot
import org.connectbot.terminal.TerminalTextPaint

/**
 * The GL surface for terminals (docs/rendering.md, "The GL desktop"), on which a GL thread draws
 * every terminal slot from a glyph atlas. Output frames run no main-thread work, no hwui, and no
 * Compose. On a [TerminalGlDesktopView] ([desktop]) it is an opaque SurfaceView below the window,
 * filling the view, and draws the desktop too: its background and each layer's [TerminalGlChrome]
 * under and over the layer's terminals. Opaque chrome hides lower layers' terminals.
 *
 * The main thread places slots and sets the chrome and preview (under [lock]); the GL thread does
 * everything else on its own Choreographer: it collects each slot's snapshots, updates their
 * instances ([TerminalGlTile], [updateGlTiles]), uploads what changed, and redraws only the frame's
 * damage ([TerminalGlScenePlanner]), which it tells the driver and SurfaceFlinger about with
 * EGL_KHR_partial_update and swap-with-damage, where they exist. Where an occluder sits above a
 * slot, the slot leaves a hole.
 */
internal class TerminalGlRenderer
private constructor(
    private val content: ViewGroup,
    private val onSurfaceDestroyed: () -> Unit = {},
) : SurfaceHolder.Callback2 {
    /**
     * A terminal drawn on the surface. Its placement is the main thread's; the rest is the GL
     * thread's.
     */
    class Slot
    internal constructor(
        val terminal: TerminalEmulatorImpl,
        fontPixels: Float,
        linear: Boolean,
        /**
         * Where the view sits in the terminal's history, kept across slots; moving it draws a frame
         * there.
         */
        internal val history: TerminalGlHistory = TerminalGlHistory(terminal.snapshot.value),
    ) {
        val id = nextId++

        val metrics: TerminalGlMetrics = cellMetrics(fontPixels, linear)

        internal var placement: TerminalGlPlacement? = null
        internal var snapshot: TerminalSnapshot? = null
        internal var drawnSequence = -1L
        internal var tile = TerminalGlTile()
        internal var scope: CoroutineScope? = null
        internal var glyphBuffer = 0
        internal var rowBuffer = 0
        internal var cursorBuffer = 0
        internal var bufferInstances = 0
        internal var cursor: FloatArray? = null
        internal val blink = TerminalGlCursorBlink()
        /**
         * Shapes this terminal's complex-script and right-to-left rows, with a layout-size paint.
         * GL thread.
         */
        internal val shaper by lazy {
            TerminalGlShaper(
                TerminalTextPaint(Typeface.MONOSPACE, metrics.fontPixels).apply {
                    if (metrics.linear) {
                        isLinearText = true
                        isSubpixelText = true
                    }
                },
            )
        }
        internal var blinkJob: Job? = null

        // Its renderer's request for a frame when its history's view moves. Main thread.
        internal var moved: (() -> Unit)? = null

        // A dead key pending at its cursor, from the main thread (under the renderer's lock).
        internal var deadKey = 0

        // Whether the cursor may blink, from the main thread (under the renderer's lock).
        internal var keyboardEnabled = false
        internal var windowFocused = false
        internal var started = false
    }

    // Display priority, as hwui's RenderThread has.
    private val thread =
        HandlerThread("tntmux-gl", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private val dispatcher = handler.asCoroutineDispatcher()
    private val lock = Any()
    private val slots = LinkedHashMap<Long, Slot>()
    private var chrome = TerminalGlChrome.EMPTY
    private var preview = TerminalGlPreview.NONE
    private val surfaceView =
        SurfaceView(content.context).apply {
            // Below the window: the desktop draws everything under the window itself, opaque.
            setZOrderOnTop(false)
            holder.setFormat(PixelFormat.OPAQUE)
            holder.addCallback(this@TerminalGlRenderer)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

    // Under lock: teardown retains the last valid buffer until the surface goes away.
    // A desktop starts suspended until its first complete scene is committed.
    private val presentation = TerminalGlPresentation(initiallyPresenting = false)

    fun suspendPresentation() {
        val wasPresenting =
            synchronized(lock) {
                val before = presentation.presenting
                presentation.suspend()
                before
            }
        if (wasPresenting) TerminalDiagnostics.breadcrumb(TerminalBreadcrumb.PRESENTATION_SUSPENDED)
    }

    fun resumePresentation() {
        val epoch = synchronized(lock) { presentation.resumeToken() ?: return }
        handler.post {
            synchronized(lock) {
                if (!presentation.resume(epoch)) return@post
            }
            TerminalDiagnostics.breadcrumb(TerminalBreadcrumb.PRESENTATION_RESUMED)
            resize.changed()
            planner.clear()
            history.clear()
            drawnChrome = null
            scheduleFrame()
        }
    }

    private var released = false

    init {
        val fill =
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        content.addView(surfaceView, 0, fill)
    }

    // --- Main thread ---

    fun add(slot: Slot) {
        synchronized(lock) { slots[slot.id] = slot }
        slot.moved = { historyMoved(slot) }
        slot.history.onMoved = slot.moved
        slot.scope =
            CoroutineScope(SupervisorJob() + dispatcher).also {
                it.launch {
                    slot.terminal.snapshot.collect { next ->
                        if (next !== slot.snapshot) {
                            slot.snapshot = next
                            slot.history.update(next)
                            blink(slot)
                            scheduleFrame()
                        }
                    }
                }
            }
    }

    fun remove(slot: Slot) {
        // A slot replacing this one may already have taken the history; else another on it takes it
        // on.
        if (slot.history.onMoved === slot.moved) {
            slot.history.onMoved =
                synchronized(lock) {
                        slots.values.firstOrNull { it !== slot && it.history === slot.history }
                    }
                    ?.moved
        }
        slot.scope?.cancel()
        if (batching) {
            batchedRemovals += slot
            return
        }
        synchronized(lock) { slots.remove(slot.id) }
        handler.post {
            if (egl != null) deleteBuffers(slot)
            scheduleFrame()
        }
    }

    /**
     * Whether [slot]'s cursor may blink: its pane takes keys, its window has focus and the display
     * started.
     */
    fun cursorFocus(
        slot: Slot,
        keyboardEnabled: Boolean,
        windowFocused: Boolean,
        started: Boolean,
    ) {
        synchronized(lock) {
            if (
                slot.keyboardEnabled == keyboardEnabled &&
                    slot.windowFocused == windowFocused &&
                    slot.started == started
            )
                return
            slot.keyboardEnabled = keyboardEnabled
            slot.windowFocused = windowFocused
            slot.started = started
        }
        handler.post { blink(slot) }
    }

    /**
     * A dead key [codePoint] pending in [slot]'s terminal (0 for none), drawn over its cursor's
     * cell as the cursor shows.
     */
    fun deadKey(slot: Slot, codePoint: Int) {
        synchronized(lock) {
            if (slot.deadKey == codePoint) return
            slot.deadKey = codePoint
        }
        handler.post { scheduleFrame() }
    }

    /**
     * [slot]'s view moved in its history ([TerminalGlHistory]): draw it there, the cursor's blink
     * stopped back in it.
     */
    private fun historyMoved(slot: Slot) {
        handler.post {
            blink(slot)
            scheduleFrame()
        }
    }

    /**
     * Places [slot]: its grid's corner and scale in the desktop's own pixels (the surface's), the
     * rect it may draw in, its layer, and its background.
     */
    fun place(
        slot: Slot,
        originX: Float,
        originY: Float,
        scale: Float,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        layer: Float,
        background: Int,
    ) {
        val placement =
            TerminalGlPlacement(
                originX,
                originY,
                scale,
                slot.metrics.cellHeight,
                left.roundToInt(),
                top.roundToInt(),
                right.roundToInt(),
                bottom.roundToInt(),
                layer,
                background,
            )
        if (batching) {
            batchedPlacements[slot] = placement
            return
        }
        synchronized(lock) {
            if (slot.placement == placement) return
            slot.placement = placement
        }
        handler.post { scheduleFrame() }
    }

    /** The desktop's chrome, from its next frame. */
    fun setChrome(next: TerminalGlChrome) {
        if (batching) {
            batchedChrome = next
            return
        }
        synchronized(lock) {
            if (chrome === next) return
            chrome = next
        }
        handler.post { scheduleFrame() }
    }

    /**
     * A desktop's camera move in progress, from its next frame ([TerminalGlPreview.NONE] when there
     * is none).
     */
    fun setPreview(next: TerminalGlPreview) {
        if (batching) {
            batchedPreview = next
            return
        }
        synchronized(lock) {
            if (preview == next) return
            preview = next
        }
        handler.post { scheduleFrame() }
    }

    // A batch's placements, chrome, preview and removals, held until it ends so that they reach one
    // frame together.
    private var batching = false
    private val batchedPlacements = LinkedHashMap<Slot, TerminalGlPlacement>()
    private var batchedChrome: TerminalGlChrome? = null
    private var batchedPreview: TerminalGlPreview? = null
    private val batchedRemovals = ArrayList<Slot>()

    /**
     * Runs [block], whose placements, chrome, preview and removals reach the screen in the same
     * frame: a frame never shows a tile's chrome moved without its terminals, or a settled camera
     * still previewed.
     */
    fun batch(block: () -> Unit) {
        if (batching) return block()
        batching = true
        try {
            block()
        } finally {
            batching = false
            val removed = ArrayList<Slot>()
            val changed =
                synchronized(lock) {
                    var any = false
                    for ((slot, placement) in batchedPlacements) {
                        if (slot.id in slots && slot.placement != placement) {
                            slot.placement = placement
                            any = true
                        }
                    }
                    batchedChrome
                        ?.takeIf { it !== chrome }
                        ?.let {
                            chrome = it
                            any = true
                        }
                    batchedPreview
                        ?.takeIf { it != preview }
                        ?.let {
                            preview = it
                            any = true
                        }
                    for (slot in batchedRemovals) if (slots.remove(slot.id) != null) removed += slot
                    any || removed.isNotEmpty()
                }
            batchedPlacements.clear()
            batchedChrome = null
            batchedPreview = null
            batchedRemovals.clear()
            if (changed)
                handler.post {
                    if (egl != null) removed.forEach(::deleteBuffers)
                    scheduleFrame()
                }
        }
    }

    // The chrome its next frame draws.
    // ast-grep-ignore: kotlin-test-hook -- what the next frame draws: Robolectric can't run GL
    fun chromeForTesting(): TerminalGlChrome = synchronized(lock) { chrome }

    // The preview the next frame draws.
    // ast-grep-ignore: kotlin-test-hook -- what the next frame draws: Robolectric can't run GL
    fun previewForTesting(): TerminalGlPreview = synchronized(lock) { preview }

    // Each placed slot's placement.
    // ast-grep-ignore: kotlin-test-hook -- what the next frame draws: Robolectric can't run GL
    fun slotPlacementsForTesting(): List<TerminalGlPlacement> =
        synchronized(lock) { slots.values.mapNotNull { it.placement } }

    // Each slot's pending dead key (0 for none), in the order slots were added.
    // ast-grep-ignore: kotlin-test-hook -- what the next frame draws: Robolectric can't run GL
    fun slotDeadKeysForTesting(): List<Int> = synchronized(lock) { slots.values.map { it.deadKey } }

    /** Takes the surface away and ends the GL thread once it has let the surface go. */
    fun release() {
        if (released) return
        suspendPresentation()
        released = true
        // Keep the last latched buffer until the window naturally detaches this child.
        // Removing it here exposes the old window's background during activity recreation.
        handler.post {
            destroyEgl()
            thread.quitSafely()
        }
    }

    // --- GL thread ---

    /**
     * Starts, restarts or stops [slot]'s cursor blink for its latest snapshot and focus
     * (TerminalGlCursorBlink), and draws a frame if that shows or hides the cursor.
     */
    private fun blink(slot: Slot) {
        val snapshot = slot.snapshot ?: return
        val blinks =
            snapshot.cursorBlink &&
                synchronized(lock) { slot.keyboardEnabled && slot.windowFocused && slot.started }
        val shown = slot.blink.shown
        // Back in history the cursor isn't on screen, so nothing blinks.
        val restart =
            slot.blink.observe(
                snapshot.cursorVisible && slot.history.live,
                blinks,
                snapshot.sequenceNumber,
            )
        if (!slot.blink.running) {
            slot.blinkJob?.cancel()
            slot.blinkJob = null
        } else if (restart || slot.blinkJob == null) {
            slot.blinkJob?.cancel()
            slot.blinkJob =
                slot.scope?.launch {
                    while (slot.blink.running) {
                        delay(TerminalGlCursorBlink.PERIOD_MS)
                        TerminalRenderTotals.blinked()
                        slot.blink.tick()
                        scheduleFrame()
                    }
                }
        }
        if (slot.blink.shown != shown) scheduleFrame()
    }

    private class Egl(
        val display: EGLDisplay,
        val context: EGLContext,
        val surface: EGLSurface,
    )

    private var egl: Egl? = null
    private var width = 0
    private var height = 0
    // The size of the buffer this frame draws into: the surface's, or right after a resize perhaps
    // the old one.
    private var frameWidth = 0
    private var frameHeight = 0
    private val resize = TerminalGlResize()
    private val redraw = TerminalGlRedraw()
    private val surfaceGeneration = java.util.concurrent.atomic.AtomicLong()

    private var program = 0
    private var quad = 0
    private var texture = 0
    private var clearFramebuffer = 0
    private var partialUpdate = false
    private val rasterizer = TerminalGlPaintRasterizer(Typeface.MONOSPACE)
    private var atlas: TerminalGlAtlas? = null
    private var atlasGeneration = -1
    // The desktop's chrome: its images' texture and instances, and what the last frame drew.
    private var chromeTexture = 0
    private var chromeBuffer = 0
    private var chromeAtlas: TerminalGlImageAtlas? = null
    private var chromeAtlasGeneration = -1
    private var drawnChrome: TerminalGlChrome? = null
    // The preview this frame draws.
    private var framePreview = TerminalGlPreview.NONE
    private var chromeFrame: TerminalGlChromeFrame? = null
    private val planner = TerminalGlScenePlanner()
    private val history = TerminalGlDamageHistory()
    private var frameScheduled = false
    private val frame = Choreographer.FrameCallback {
        frameScheduled = false
        drawFrame()
    }
    private var upload = ByteBuffer.allocateDirect(4).order(ByteOrder.LITTLE_ENDIAN)
    private var texels = IntArray(0)
    private var rowTable = FloatArray(0)
    private var uniforms = IntArray(0)

    private fun scheduleFrame() {
        if (frameScheduled || egl == null) return
        frameScheduled = true
        Choreographer.getInstance().postFrameCallback(frame)
    }

    // Whether its surface asks the display for 120 Hz (the desktop's, while someone interacts), and
    // the rate it last asked.
    private var highRate = false

    // ast-grep-ignore: kotlin-test-hook -- Robolectric's SurfaceView has no Surface to take a rate
    internal var votedForTesting: Float? = null
        private set

    /** Asks the display for 120 Hz while [on]. Main thread. */
    fun askHighRate(on: Boolean) {
        highRate = on
        voteRate(surfaceView.holder.surface)
    }

    // Surface.setFrameRate: 0 leaves the rate to the system. The desktop asks only from API 35. (A
    // holder can have
    // no surface yet.)
    private fun voteRate(surface: Surface?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        val rate = if (highRate) HIGH_RATE else 0f
        votedForTesting = rate
        if (surface?.isValid == true)
            surface.setFrameRate(rate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (released) return
        val gen = surfaceGeneration.incrementAndGet()
        TerminalDiagnostics.breadcrumb(TerminalBreadcrumb.SURFACE_CREATED, arg0 = gen.toInt())
        val surface = holder.surface
        voteRate(surface)
        handler.post { createEgl(surface) }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
        if (released) return
        handler.post {
            width = w
            height = h
            resize.changed()
            planner.clear()
            history.clear()
            drawnChrome = null
            scheduleFrame()
        }
    }

    override fun surfaceRedrawNeeded(holder: SurfaceHolder) {
        // minSdk is 26: Android uses the asynchronous implementation below.
        surfaceRedrawNeededAsync(holder, Runnable {})
    }

    override fun surfaceRedrawNeededAsync(holder: SurfaceHolder, drawingFinished: Runnable) {
        val generation = surfaceGeneration.get()
        // SurfaceView can request this during its parent's layout. Wait until that pass has
        // published the desktop's matching scene before queuing the GL redraw.
        content.post {
            if (released || generation != surfaceGeneration.get()) {
                drawingFinished.run()
            } else {
                handler.post {
                    if (
                        generation != surfaceGeneration.get() ||
                            egl == null ||
                            width <= 0 ||
                            height <= 0
                    ) {
                        drawingFinished.run()
                    } else {
                        redraw.request(drawingFinished)
                        resize.changed()
                        planner.clear()
                        history.clear()
                        drawnChrome = null
                        scheduleFrame()
                    }
                }
            }
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        onSurfaceDestroyed()
        val gen = surfaceGeneration.incrementAndGet()
        TerminalDiagnostics.breadcrumb(TerminalBreadcrumb.SURFACE_DESTROYED, arg0 = gen.toInt())
        // The surface must be released before this returns.
        val done = CountDownLatch(1)
        val accepted = handler.post {
            destroyEgl()
            done.countDown()
        }
        // A rejected post means release already destroyed EGL and quit the thread.
        if (accepted) done.await()
    }

    private fun createEgl(surface: android.view.Surface) {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (
            display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, version, 0, version, 1)
        ) {
            TerminalDiagnostics.warn(TerminalWarning.EGL_DISPLAY)
            Log.e(TAG, "no EGL display")
            return
        }
        val attributes =
            intArrayOf(
                EGL14.EGL_RED_SIZE,
                8,
                EGL14.EGL_GREEN_SIZE,
                8,
                EGL14.EGL_BLUE_SIZE,
                8,
                EGL14.EGL_ALPHA_SIZE,
                8,
                EGL14.EGL_RENDERABLE_TYPE,
                EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE,
                EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE,
            )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        if (
            !EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) || count[0] == 0
        ) {
            TerminalDiagnostics.warn(TerminalWarning.EGL_CONFIG)
            Log.e(TAG, "no GLES 3 config")
            EGL14.eglTerminate(display)
            return
        }
        val config = configs[0]!!
        val context =
            EGL14.eglCreateContext(
                display,
                config,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE),
                0,
            )
        val eglSurface =
            if (context == EGL14.EGL_NO_CONTEXT) EGL14.EGL_NO_SURFACE
            else
                EGL14.eglCreateWindowSurface(
                    display,
                    config,
                    surface,
                    intArrayOf(EGL14.EGL_NONE),
                    0,
                )
        if (
            eglSurface == EGL14.EGL_NO_SURFACE ||
                !EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
        ) {
            TerminalDiagnostics.warn(TerminalWarning.EGL_CONTEXT_OR_SURFACE)
            Log.e(TAG, "no GLES 3 context or surface: ${EGL14.eglGetError()}")
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
            return
        }
        egl = Egl(display, context, eglSurface)
        val extensions = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS)
        // EGL_KHR_partial_update brings its own buffer age query (EGL_BUFFER_AGE_KHR).
        partialUpdate =
            "EGL_KHR_partial_update" in extensions &&
                "EGL_KHR_swap_buffers_with_damage" in extensions &&
                TerminalGlDamageCalls.available
        setUpGl()
        atlas = TerminalGlAtlas(ATLAS_SIZE, rasterizer)
        atlasGeneration = -1
        chromeAtlas = TerminalGlImageAtlas(CHROME_WIDTH, CHROME_HEIGHT)
        chromeAtlasGeneration = -1
        drawnChrome = null
        chromeFrame = null
        synchronized(lock) { slots.values.toList() }
            .forEach {
                it.tile = TerminalGlTile()
                it.bufferInstances = 0
                it.cursor = null
                // A blink stopped with the old surface starts again.
                blink(it)
            }
        planner.clear()
        history.clear()
        scheduleFrame()
    }

    private fun destroyEgl() {
        redraw.cancel()
        val e = egl ?: return
        EGL14.eglMakeCurrent(
            e.display,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_CONTEXT,
        )
        EGL14.eglDestroySurface(e.display, e.surface)
        EGL14.eglDestroyContext(e.display, e.context)
        EGL14.eglTerminate(e.display)
        egl = null
        synchronized(lock) { slots.values.toList() }
            .forEach {
                it.glyphBuffer = 0
                it.rowBuffer = 0
                it.cursorBuffer = 0
                // No surface to blink on: wake no more until there is one.
                it.blinkJob?.cancel()
                it.blinkJob = null
                it.blink.reset()
            }
        atlas?.reset()
        chromeTexture = 0
        chromeBuffer = 0
        chromeAtlas = null
        chromeFrame = null
        drawnChrome = null
    }

    private fun setUpGl() {
        program = link(VERTEX, FRAGMENT)
        uniforms = UNIFORMS.map { GLES30.glGetUniformLocation(program, it) }.toIntArray()
        quad = buffers(1)[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quad)
        val corners = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            corners.size * 4,
            floats(corners),
            GLES30.GL_STATIC_DRAW,
        )
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        texture = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, ATLAS_SIZE, ATLAS_SIZE)
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_MIN_FILTER,
            GLES30.GL_NEAREST,
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_MAG_FILTER,
            GLES30.GL_NEAREST,
        )
        GLES30.glGenFramebuffers(1, ids, 0)
        clearFramebuffer = ids[0]
        GLES30.glGenTextures(1, ids, 0)
        chromeTexture = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, chromeTexture)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, CHROME_WIDTH, CHROME_HEIGHT)
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_MIN_FILTER,
            GLES30.GL_NEAREST,
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_MAG_FILTER,
            GLES30.GL_NEAREST,
        )
        chromeBuffer = buffers(1)[0]
    }

    private fun drawFrame() {
        val e = egl ?: return
        val atlas = atlas ?: return
        if (width == 0 || height == 0) return
        // One consistent placement per slot (and chrome and preview) for the whole frame; the main
        // thread may move them meanwhile.
        val (placements, frameChrome) =
            synchronized(lock) {
                if (!presentation.presenting) return
                framePreview = preview
                Pair(
                    slots.values
                        .filter { it.placement != null && it.snapshot != null }
                        .associateWith { it.placement!! },
                    chrome,
                )
            }
        // The desktop's opaque chrome hides lower layers' terminals; a new chrome repaints what it
        // changed,
        // and a new preview everything.
        var chromeDamage = updateChrome(frameChrome)?.map(framePreview::rect)
        if (planner.previewChanged(framePreview)) chromeDamage = null
        val occluded = chromeFrame?.occluders.orEmpty().map(framePreview::occluder)
        val live = placements.keys.toList()
        updateGlTiles(atlas, live.map { it.tile }) { tile ->
            val slot = live.first { it.tile === tile }
            val snapshot = slot.snapshot!!
            val view = slot.history.view()
            // A pending dead key shows only at a live cursor.
            val dead =
                synchronized(lock) { slot.deadKey }
                    .takeIf { it != 0 && slot.history.scrolledBack == 0 }
            tile.update(
                view.lines,
                snapshot.cols,
                slot.metrics.copy(scale = placements.getValue(slot).scale),
                atlas,
                slot.terminal.autoDetectUrls,
                slot.shaper.layouts(view, slot.metrics.cellWidth),
                dead?.let { TerminalGlDeadKey(snapshot.cursorRow, snapshot.cursorCol, it) },
            )
        }
        uploadAtlas(atlas)
        // Whether this frame shows a terminal's new screen (TerminalRenderTotals.frameListener).
        var newScreen = false
        for (slot in live) {
            uploadSlot(slot)
            val snapshot = slot.snapshot!!
            // A snapshot that changes nothing visible is on screen once its frame would have drawn,
            // as with hwui.
            if (snapshot.sequenceNumber != slot.drawnSequence) {
                slot.drawnSequence = snapshot.sequenceNumber
                slot.terminal.drawnSnapshotSequence.set(snapshot.sequenceNumber)
                TerminalFrameTrace.draw(snapshot)
                newScreen = true
            }
        }
        val byId = live.associateBy { it.id }
        // Where each terminal lands: under a preview, moved and scaled, its glyphs drawn from the
        // rasters it has.
        val shown = placements.mapValues { framePreview.placement(it.value) }
        val placed = shown.entries.associate { (slot, placement) -> slot.id to placement }
        val whole = intArrayOf(0, 0, width, height)
        // Ink overflows a row by the atlas's overflow at the scale its rasters are made for, the
        // placed one.
        val slotDamage =
            planner.damage(
                placed,
                occluded,
                { byId[it]?.tile?.damagedRows },
                { byId[it]?.tile?.rows ?: 0 },
                { id ->
                    atlas.verticalOverflow / (byId[id]?.let(placements::get)?.scale ?: 1f) + 1f
                },
            )
        val damage =
            when {
                chromeDamage == null || resize.whole || redraw.pending -> listOf(whole)
                chromeDamage.isEmpty() -> slotDamage
                else -> TerminalGlDamage.merge(slotDamage + chromeDamage)
            }
        if (damage.isEmpty()) {
            // A new screen that changes nothing visible shows without a frame.
            if (newScreen) TerminalRenderTotals.frameListener?.invoke(0, true)
            return
        }
        var frameDamage =
            if (damage.size > TerminalGlDamage.MAX_RECTS) listOf(TerminalGlDamage.bounds(damage))
            else damage
        var region = listOf(whole)
        frameWidth = width
        frameHeight = height
        val age = IntArray(1)
        if (partialUpdate) {
            EGL14.eglQuerySurface(e.display, e.surface, BUFFER_AGE, age, 0)
        } else if (resize.whole || redraw.pending) {
            // A GL write acquires this frame's buffer even without buffer-age support.
            // This is a whole-frame redraw, so what the frame draws next replaces the clear.
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        }
        val size = intArrayOf(width, height)
        val known =
            (resize.whole || redraw.pending) &&
                EGL14.eglQuerySurface(e.display, e.surface, EGL14.EGL_WIDTH, size, 0) &&
                EGL14.eglQuerySurface(e.display, e.surface, EGL14.EGL_HEIGHT, size, 1)
        val fits = known && size[0] == width && size[1] == height
        if (known && !fits && size[0] > 0 && size[1] > 0) {
            frameWidth = size[0]
            frameHeight = size[1]
            frameDamage = listOf(intArrayOf(0, 0, frameWidth, frameHeight))
            region = frameDamage
        } else if (partialUpdate) {
            region = history.region(frameDamage, age[0], whole)
        }
        if (partialUpdate) {
            TerminalGlDamageCalls.setDamage(
                TerminalGlDamage.toEgl(region, frameHeight),
                region.size,
            )
        }
        history.record(frameDamage)
        var repainted = 0L
        for (r in region) repainted += r[2].toLong() * r[3]
        draw(
            region,
            live.sortedBy { shown.getValue(it).layer }.map { it to shown.getValue(it) },
            occluded,
        )
        val swapped =
            synchronized(lock) {
                // A frame already drawing when teardown began must not publish cleanup's empty
                // scene.
                if (!presentation.presenting) return
                if (partialUpdate) {
                    TerminalGlDamageCalls.swap(
                        TerminalGlDamage.toEgl(frameDamage, frameHeight),
                        frameDamage.size,
                    )
                } else {
                    EGL14.eglSwapBuffers(e.display, e.surface)
                }
            }
        if (redraw.pending) {
            if (redraw.drawn(swapped, fits, sizeKnown = known)) {
                TerminalDiagnostics.warn(TerminalWarning.SURFACE_REDRAW)
                Log.e(TAG, "surface redraw failed; releasing pending window synchronization")
            }
            if (redraw.pending) scheduleFrame()
        }
        TerminalRenderTotals.frameListener?.invoke(repainted, newScreen)
        // After a resize, until a frame lands in a buffer of the new size.
        if (resize.drawn(fits)) scheduleFrame()
    }

    private fun draw(
        region: List<IntArray>,
        slots: List<Pair<Slot, TerminalGlPlacement>>,
        occluded: List<TerminalGlOccluder>,
    ) {
        GLES30.glViewport(0, 0, frameWidth, frameHeight)
        GLES30.glUseProgram(program)
        GLES30.glUniform2f(uniforms[VIEWPORT], frameWidth.toFloat(), frameHeight.toFloat())
        GLES30.glUniform1i(uniforms[TEXTURE], 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        val frame = chromeFrame
        // The desktop's background under everything.
        val background = drawnChrome?.background ?: 0
        for (step in
            TerminalGlFramePlan.steps(
                region,
                background,
                frame,
                slots.map { it.second },
                occluded,
                framePreview,
            )) {
            scissor(step.rect)
            when (step) {
                is TerminalGlDrawStep.Clear -> {
                    val c = step.color
                    GLES30.glClearColor(
                        ((c ushr 16) and 0xFF) / 255f,
                        ((c ushr 8) and 0xFF) / 255f,
                        (c and 0xFF) / 255f,
                        (c ushr 24) / 255f,
                    )
                    GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                }
                is TerminalGlDrawStep.Chrome -> drawChrome(step.start, step.end)
                is TerminalGlDrawStep.Terminal -> {
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
                    val (slot, placement) = slots[step.slot]
                    drawSlot(slot, placement)
                }
            }
        }
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
    }

    /**
     * The desktop's [chrome] for this frame: its images placed and uploaded and its instances
     * uploaded when it or the images' texture changed. Returns the rects that changed since the
     * last frame, or null when everything did.
     */
    private fun updateChrome(chrome: TerminalGlChrome): List<IntArray>? {
        val atlas = chromeAtlas ?: return emptyList()
        if (chrome === drawnChrome && atlas.generation == chromeAtlasGeneration) return emptyList()
        val damage = TerminalGlChromeFrame.damage(drawnChrome, chrome)
        val frame = TerminalGlChromeFrame(chrome, atlas)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, chromeTexture)
        for (upload in atlas.pending) {
            val count = upload.width * upload.height
            if (upload.pixels.isEmpty() || count == 0) continue
            if (this.upload.capacity() < count * 4)
                this.upload = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.LITTLE_ENDIAN)
            if (texels.size < count) texels = IntArray(count)
            for (i in 0 until count) {
                val p = upload.pixels[i]
                texels[i] =
                    (p and 0xFF00FF00.toInt()) or ((p ushr 16) and 0xFF) or ((p and 0xFF) shl 16)
            }
            this.upload.clear()
            this.upload.asIntBuffer().put(texels, 0, count)
            this.upload.limit(count * 4)
            GLES30.glTexSubImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                upload.x,
                upload.y,
                upload.width,
                upload.height,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_BYTE,
                this.upload,
            )
        }
        atlas.pending.clear()
        chromeAtlasGeneration = atlas.generation
        if (frame.instances.isNotEmpty()) {
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, chromeBuffer)
            GLES30.glBufferData(
                GLES30.GL_ARRAY_BUFFER,
                frame.instances.size * 4,
                floats(frame.instances),
                GLES30.GL_DYNAMIC_DRAW,
            )
        }
        drawnChrome = chrome
        chromeFrame = frame
        return damage
    }

    /**
     * The chrome instances from [start] to [end] (under or over a layer's terminals), within the
     * scissor.
     */
    private fun drawChrome(start: Int, end: Int) {
        if (end <= start) return
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, chromeTexture)
        // Chrome is in the desktop's pixels, where the preview puts them.
        GLES30.glUniform2f(uniforms[ORIGIN], framePreview.x, framePreview.y)
        GLES30.glUniform1f(uniforms[SCALE], framePreview.scale)
        GLES30.glUniform1f(uniforms[ROW_HEIGHT], 0f)
        GLES30.glUniform1i(uniforms[MODE], 1)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quad)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)
        GLES30.glVertexAttribDivisor(0, 0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, chromeBuffer)
        val stride = TerminalGlTile.FLOATS * 4
        for (attribute in 1..3) {
            GLES30.glEnableVertexAttribArray(attribute)
            GLES30.glVertexAttribPointer(
                attribute,
                4,
                GLES30.GL_FLOAT,
                false,
                stride,
                start * stride + (attribute - 1) * 16,
            )
            GLES30.glVertexAttribDivisor(attribute, 1)
        }
        // Every chrome instance sits in row 0 at the desktop's corner.
        GLES30.glDisableVertexAttribArray(4)
        GLES30.glVertexAttrib1f(4, 0f)
        GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, end - start)
        GLES30.glEnableVertexAttribArray(4)
    }

    private fun drawSlot(slot: Slot, placement: TerminalGlPlacement) {
        val tile = slot.tile
        if (slot.glyphBuffer == 0 || tile.rows == 0) return
        GLES30.glUniform2f(uniforms[ORIGIN], placement.originX, placement.originY)
        GLES30.glUniform1f(uniforms[SCALE], placement.scale)
        GLES30.glUniform1f(uniforms[ROW_HEIGHT], placement.rowHeight)
        val instances = tile.rows * tile.columns
        // Backgrounds, opaque; then glyphs and decorations, premultiplied over them.
        bind(slot, lane = 0, columns = tile.columns)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ZERO)
        GLES30.glUniform1i(uniforms[MODE], 0)
        GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, instances)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUniform1i(uniforms[MODE], 1)
        for (lane in 1..2) {
            if (lane == 2 && !tile.decorated) continue
            bind(slot, lane, columns = tile.columns)
            GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, instances)
        }
        val cursor = slot.cursor
        if (cursor != null && slot.blink.shown) {
            // A pending dead key draws first, as a glyph, so that the cursor inverts it.
            val dead = cursor.size > CURSOR_FLOATS
            if (dead) {
                bindCursor(slot, 0)
                GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, 1)
            }
            // The cursor inverts its cell's color and leaves its alpha.
            bindCursor(slot, if (dead) 1 else 0)
            GLES30.glBlendFuncSeparate(
                GLES30.GL_ONE_MINUS_DST_COLOR,
                GLES30.GL_ZERO,
                GLES30.GL_ZERO,
                GLES30.GL_ONE,
            )
            GLES30.glUniform1i(uniforms[MODE], 0)
            GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, 1)
        }
    }

    /** The slot's instances: backgrounds, glyphs and decorations share one buffer, a lane each. */
    private fun bind(slot: Slot, lane: Int, columns: Int) {
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quad)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)
        GLES30.glVertexAttribDivisor(0, 0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, slot.glyphBuffer)
        val base = lane * slot.bufferInstances * TerminalGlTile.FLOATS * 4
        val stride = TerminalGlTile.FLOATS * 4
        for (attribute in 1..3) {
            GLES30.glEnableVertexAttribArray(attribute)
            GLES30.glVertexAttribPointer(
                attribute,
                4,
                GLES30.GL_FLOAT,
                false,
                stride,
                base + (attribute - 1) * 16,
            )
            GLES30.glVertexAttribDivisor(attribute, 1)
        }
        // One row per slot: each of a slot's instances reads its row.
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, slot.rowBuffer)
        GLES30.glEnableVertexAttribArray(4)
        GLES30.glVertexAttribPointer(4, 1, GLES30.GL_FLOAT, false, 4, 0)
        GLES30.glVertexAttribDivisor(4, columns)
    }

    /** The cursor buffer's [instance]: the cursor, or a pending dead key's glyph before it. */
    private fun bindCursor(slot: Slot, instance: Int) {
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, slot.cursorBuffer)
        val stride = CURSOR_FLOATS * 4
        val start = instance * stride
        for (attribute in 1..3) {
            GLES30.glVertexAttribPointer(
                attribute,
                4,
                GLES30.GL_FLOAT,
                false,
                stride,
                start + (attribute - 1) * 16,
            )
            GLES30.glVertexAttribDivisor(attribute, 1)
        }
        GLES30.glVertexAttribPointer(
            4,
            1,
            GLES30.GL_FLOAT,
            false,
            stride,
            start + TerminalGlTile.FLOATS * 4,
        )
        GLES30.glVertexAttribDivisor(4, 1)
    }

    private fun uploadAtlas(atlas: TerminalGlAtlas) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        if (atlas.generation != atlasGeneration) {
            atlasGeneration = atlas.generation
            // A new generation starts from transparent texels, so filtered edges never sample old
            // ink.
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, clearFramebuffer)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D,
                texture,
                0,
            )
            GLES30.glViewport(0, 0, ATLAS_SIZE, ATLAS_SIZE)
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            GLES30.glClearColor(0f, 0f, 0f, 0f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        }
        for (pending in atlas.pending) {
            val raster = pending.raster
            val count = raster.width * raster.height
            if (upload.capacity() < count * 4)
                upload = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.LITTLE_ENDIAN)
            if (texels.size < count) texels = IntArray(count)
            // ARGB ints as RGBA bytes: little-endian ABGR.
            for (i in 0 until count) {
                val p = raster.pixels[i]
                texels[i] =
                    (p and 0xFF00FF00.toInt()) or ((p ushr 16) and 0xFF) or ((p and 0xFF) shl 16)
            }
            upload.clear()
            upload.asIntBuffer().put(texels, 0, count)
            upload.limit(count * 4)
            GLES30.glTexSubImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                pending.x,
                pending.y,
                raster.width,
                raster.height,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_BYTE,
                upload,
            )
        }
        atlas.pending.clear()
    }

    private fun uploadSlot(slot: Slot) {
        val tile = slot.tile
        val instances = tile.rows * tile.columns
        if (slot.glyphBuffer == 0) {
            val ids = buffers(3)
            slot.glyphBuffer = ids[0]
            slot.rowBuffer = ids[1]
            slot.cursorBuffer = ids[2]
            slot.bufferInstances = 0
        }
        val rowFloats = tile.columns * TerminalGlTile.FLOATS
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, slot.glyphBuffer)
        if (slot.bufferInstances != instances) {
            // Backgrounds, glyphs and decorations, each one slot of instances per row.
            slot.bufferInstances = instances
            GLES30.glBufferData(
                GLES30.GL_ARRAY_BUFFER,
                instances * LANES * TerminalGlTile.FLOATS * 4,
                null,
                GLES30.GL_DYNAMIC_DRAW,
            )
            tile.uploads.set(0, tile.rows)
        }
        var slotIndex = tile.uploads.nextSetBit(0)
        while (slotIndex in 0 until tile.rows) {
            var last = slotIndex
            while (last + 1 < tile.rows && tile.uploads.get(last + 1)) last++
            val start = slotIndex * rowFloats
            val count = (last - slotIndex + 1) * rowFloats
            GLES30.glBufferSubData(
                GLES30.GL_ARRAY_BUFFER,
                start * 4,
                count * 4,
                floats(tile.backgrounds, start, count),
            )
            GLES30.glBufferSubData(
                GLES30.GL_ARRAY_BUFFER,
                (instances * TerminalGlTile.FLOATS + start) * 4,
                count * 4,
                floats(tile.glyphs, start, count),
            )
            GLES30.glBufferSubData(
                GLES30.GL_ARRAY_BUFFER,
                (2 * instances * TerminalGlTile.FLOATS + start) * 4,
                count * 4,
                floats(tile.decorations, start, count),
            )
            slotIndex = tile.uploads.nextSetBit(last + 1)
        }
        if (!tile.damagedRows.isEmpty || tile.rebuilt) {
            if (rowTable.size < tile.rows) rowTable = FloatArray(tile.rows)
            for (i in 0 until tile.rows) rowTable[i] = tile.rowOfSlot[i].toFloat()
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, slot.rowBuffer)
            GLES30.glBufferData(
                GLES30.GL_ARRAY_BUFFER,
                tile.rows * 4,
                floats(rowTable, 0, tile.rows),
                GLES30.GL_DYNAMIC_DRAW,
            )
        }
        updateCursor(slot)
    }

    /**
     * The cursor, in the shape termlib's [cursorBounds] gives it (a block, underline, or bar,
     * across a wide cell), inverting what is under it. Its row redraws when it moves, changes, or
     * blinks.
     */
    private fun updateCursor(slot: Slot) {
        val snapshot = slot.snapshot!!
        val tile = slot.tile
        val m = slot.metrics
        val row = snapshot.cursorRow
        // Back in history, the cursor's row isn't on screen, so the cursor hides.
        val cursor =
            if (
                snapshot.cursorVisible &&
                    slot.blink.shown &&
                    slot.history.scrolledBack == 0 &&
                    row in 0 until tile.rows &&
                    snapshot.cursorCol in 0 until tile.columns
            ) {
                val quad =
                    terminalGlCursor(
                        snapshot.lines[row],
                        row,
                        snapshot.cursorCol,
                        snapshot.cursorShape,
                        m,
                        tile.shaped(row),
                    )
                tile.deadKey?.let { it + quad } ?: quad
            } else null
        val before = slot.cursor
        if (!tile.rebuilt && (cursor?.contentEquals(before) ?: (before == null))) return
        before?.let { tile.damagedRows.set(it[it.size - 1].toInt()) }
        slot.cursor = cursor
        if (cursor == null) return
        tile.damagedRows.set(row)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, slot.cursorBuffer)
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            cursor.size * 4,
            floats(cursor, 0, cursor.size),
            GLES30.GL_DYNAMIC_DRAW,
        )
    }

    private fun deleteBuffers(slot: Slot) {
        if (slot.glyphBuffer != 0)
            GLES30.glDeleteBuffers(
                3,
                intArrayOf(slot.glyphBuffer, slot.rowBuffer, slot.cursorBuffer),
                0,
            )
        slot.glyphBuffer = 0
        slot.rowBuffer = 0
        slot.cursorBuffer = 0
    }

    private fun scissor(r: IntArray) = GLES30.glScissor(r[0], frameHeight - r[1] - r[3], r[2], r[3])

    private var staging = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())

    private fun floats(data: FloatArray, start: Int, count: Int): ByteBuffer {
        if (staging.capacity() < count * 4)
            staging = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder())
        staging.clear()
        staging.asFloatBuffer().put(data, start, count)
        staging.limit(count * 4)
        return staging
    }

    private fun floats(data: FloatArray): ByteBuffer = floats(data, 0, data.size)

    private fun buffers(count: Int): IntArray =
        IntArray(count).also { GLES30.glGenBuffers(count, it, 0) }

    private fun link(vertex: String, fragment: String): Int {
        fun compile(type: Int, source: String): Int =
            GLES30.glCreateShader(type).also {
                GLES30.glShaderSource(it, source)
                GLES30.glCompileShader(it)
                val ok = IntArray(1)
                GLES30.glGetShaderiv(it, GLES30.GL_COMPILE_STATUS, ok, 0)
                if (ok[0] == 0) {
                    TerminalDiagnostics.warn(TerminalWarning.SHADER_COMPILE)
                    Log.e(TAG, "shader: " + GLES30.glGetShaderInfoLog(it))
                }
            }
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, compile(GLES30.GL_VERTEX_SHADER, vertex))
        GLES30.glAttachShader(program, compile(GLES30.GL_FRAGMENT_SHADER, fragment))
        GLES30.glLinkProgram(program)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linked, 0)
        if (linked[0] == 0) {
            TerminalDiagnostics.warn(TerminalWarning.PROGRAM_LINK)
            Log.e(TAG, "program: " + GLES30.glGetProgramInfoLog(program))
        }
        return program
    }

    companion object {
        /** The rate a surface asks of the display while someone interacts. */
        const val HIGH_RATE = 120f
        private const val TAG = "TerminalGl"
        private const val LANES = 3
        // A cursor buffer instance: a quad and its row.
        private const val CURSOR_FLOATS = TerminalGlTile.FLOATS + 1
        private const val ATLAS_SIZE = 2048
        // Chrome's images: titles and icons, a few per tile, each at most a screen wide (8 MB).
        private const val CHROME_WIDTH = 2048
        private const val CHROME_HEIGHT = 1024
        private const val BUFFER_AGE = 0x313D
        private val UNIFORMS =
            listOf("uViewport", "uOrigin", "uScale", "uRowHeight", "uAtlas", "uMode")
        private const val VIEWPORT = 0
        private const val ORIGIN = 1
        private const val SCALE = 2
        private const val ROW_HEIGHT = 3
        private const val TEXTURE = 4
        private const val MODE = 5
        private var nextId = 0L

        /**
         * A cell's metrics: fractional at a fixed size ([linear]), else measured from the paint.
         */
        fun cellMetrics(fontPixels: Float, linear: Boolean): TerminalGlMetrics =
            if (linear) {
                val geometry = TerminalFontGeometry(Typeface.MONOSPACE)
                TerminalGlMetrics(
                    fontPixels,
                    geometry.cellWidth(fontPixels),
                    geometry.cellHeight(fontPixels),
                    geometry.baseline(fontPixels),
                    1f,
                    linear = true,
                )
            } else {
                val paint = TerminalTextPaint(Typeface.MONOSPACE, fontPixels)
                val font = paint.fontMetrics
                TerminalGlMetrics(
                    fontPixels,
                    paint.measureText("M"),
                    kotlin.math.ceil(font.descent - font.ascent).takeIf { it > 0f } ?: 20f,
                    kotlin.math.ceil(-font.ascent),
                    1f,
                    linear = false,
                )
            }

        /**
         * A [TerminalGlDesktopView]'s own renderer, until [release]. Its surface is below the
         * window and fills [host]. Main thread.
         */
        fun desktop(host: ViewGroup, onSurfaceDestroyed: () -> Unit = {}): TerminalGlRenderer =
            TerminalGlRenderer(host, onSurfaceDestroyed)

        private const val VERTEX =
            """#version 300 es
layout(location=0) in vec2 aCorner;
layout(location=1) in vec4 aRect;
layout(location=2) in vec4 aUv;
layout(location=3) in vec4 aColor;
layout(location=4) in float aRow;
uniform vec2 uViewport;
uniform vec2 uOrigin;
uniform float uScale;
uniform float uRowHeight;
// The quad's first pixel and its size in pixels; its raster's first texel and size in texels.
flat out ivec2 vStart;
flat out ivec2 vSpan;
flat out ivec4 vRaster;
out vec4 vColor;
void main() {
    // The terminal's corner and each corner within it snap to whole pixels apart (TerminalGlSnap.edge):
    // a raster's texels land one per pixel, and a cell's size and phase don't change as the tile moves.
    vec2 top = aRect.xy + vec2(0.0, aRow * uRowHeight);
    vec2 bottom = top + aRect.zw;
    // A quad down its whole row ends to the bit where the next row starts (TerminalGlSnap.bottom).
    if (aRect.y == 0.0 && aRect.w == uRowHeight) bottom.y = (aRow + 1.0) * uRowHeight;
    vec2 origin = floor(uOrigin + 0.5);
    // Half a pixel rounds up; scaled, the bias (TerminalGlSnap.BIAS) keeps float error from splitting a row.
    float bias = uScale == 1.0 ? 0.0 : 1.0 / 1024.0;
    vec2 a = origin + floor(top * uScale + 0.5 + bias);
    vec2 b = origin + floor(bottom * uScale + 0.5 + bias);
    vec2 p = mix(a, b, aCorner);
    gl_Position = vec4(p.x / uViewport.x * 2.0 - 1.0, 1.0 - p.y / uViewport.y * 2.0, 0.0, 1.0);
    // An empty instance, or a slot drawn at no row, falls outside the surface.
    if (aRect.z == 0.0 || aRow < 0.0) gl_Position = vec4(2.0, 2.0, 0.0, 1.0);
    vStart = ivec2(a);
    vSpan = ivec2(b - a);
    vRaster = ivec4(aUv.xy, aUv.zw - aUv.xy);
    vColor = aColor;
}
"""

        private const val FRAGMENT =
            """#version 300 es
precision mediump float;
precision highp int;
uniform highp vec2 uViewport;
uniform sampler2D uAtlas;
uniform int uMode;
flat in ivec2 vStart;
flat in ivec2 vSpan;
flat in ivec4 vRaster;
in vec4 vColor;
out vec4 o;
void main() {
    if (uMode == 0) { o = vec4(vColor.rgb, 1.0); return; }
    // The pixel's texel in whole numbers, as TerminalGlSnap.texel takes it: texel for pixel while the
    // quad is within a pixel of its raster's size (a box cell a pixel larger repeats its last texel,
    // reaching its neighbour), else the texel under the pixel's centre. The surface's rows count down.
    // The branches follow the quad, so at rest (texel for pixel) and on fills (one texel) no division runs.
    ivec2 texel = ivec2(int(gl_FragCoord.x), int(uViewport.y - gl_FragCoord.y)) - vStart;
    ivec2 size = vRaster.zw;
    if (size.x > 1 && abs(vSpan.x - size.x) > 1) texel.x = (2 * texel.x + 1) * size.x / (2 * vSpan.x);
    if (size.y > 1 && abs(vSpan.y - size.y) > 1) texel.y = (2 * texel.y + 1) * size.y / (2 * vSpan.y);
    vec4 t = texelFetch(uAtlas, vRaster.xy + min(texel, size - 1), 0);
    // Glyphs are premultiplied: white coverage takes the cell's color; emoji keep theirs.
    o = vColor.a < 0.0 ? t : vColor * t.a;
}
"""
    }
}

/**
 * EGL's damage entry points (EGL_KHR_partial_update, EGL_KHR_swap_buffers_with_damage), which
 * `android.opengl` lacks.
 */
internal object TerminalGlDamageCalls {
    val available: Boolean =
        try {
            System.loadLibrary("tntmux_gl")
            init()
        } catch (e: UnsatisfiedLinkError) {
            false
        }

    @JvmStatic private external fun init(): Boolean

    @JvmStatic external fun setDamage(rects: IntArray, count: Int): Boolean

    @JvmStatic external fun swap(rects: IntArray, count: Int): Boolean
}
