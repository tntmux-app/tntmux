package com.tntmux.feature.desktop

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow

/** A finger on the desktop: its pointer [id] and where it is, in the desktop's pixels. */
internal data class DesktopPointer(val id: Long, val x: Float, val y: Float)

/**
 * A touch's fingers by their MotionEvent pointer ids, each finger that comes down a new one:
 * Android gives a lifted finger's id to the next, which must not inherit the first's origin.
 */
internal class DesktopFingers {
    private val ids = HashMap<Int, Long>()
    private var next = 0L

    /** The finger with [pointer] id came down. */
    fun down(pointer: Int) {
        ids[pointer] = next++
    }

    /** The finger with [pointer] id went up. */
    fun up(pointer: Int) {
        ids.remove(pointer)
    }

    /** The finger with [pointer] id. */
    fun id(pointer: Int): Long = ids.getOrPut(pointer) { next++ }
}

/**
 * What a finger is on: the topmost tile and its chrome ([desktopTarget]), and whether that is the
 * title's Fullscreen/Restore [button] or its [chip], which opens the tile's menu; or a [control] in
 * the tile's body, or a notice [covering] its terminal; or the [edge] whose mark a clipped grid's
 * [DesktopChrome.PAN] is.
 */
internal data class DesktopHit(
    val target: DesktopTarget,
    val button: Boolean = false,
    val chip: Boolean = false,
    val control: TileControl? = null,
    val covering: Boolean = false,
    val edge: ClipEdge? = null,
)

/**
 * How the fingers held through two events moved, as Compose's calculatePan, calculateCentroid, and
 * calculateZoom take it: the centroid's move ([panX], [panY]), the centroid now, and the change in
 * the fingers' mean distance from it.
 */
internal data class DesktopPointerMove(
    val panX: Float,
    val panY: Float,
    val centroidX: Float,
    val centroidY: Float,
    val zoom: Float,
)

/**
 * How the fingers pressed in both [before] and [after] moved; null when no finger was pressed in
 * both.
 */
internal fun desktopPointerMove(
    before: List<DesktopPointer>,
    after: List<DesktopPointer>,
): DesktopPointerMove? {
    val previous = before.associateBy { it.id }
    val now = after.filter { it.id in previous }
    if (now.isEmpty()) return null
    val then = now.map { previous.getValue(it.id) }
    fun centroid(fingers: List<DesktopPointer>) =
        fingers.map { it.x }.average() to fingers.map { it.y }.average()
    fun size(fingers: List<DesktopPointer>, c: Pair<Double, Double>) =
        fingers.map { hypot(it.x - c.first, it.y - c.second) }.average()
    val c = centroid(now)
    val p = centroid(then)
    val size = size(now, c)
    val sizeBefore = size(then, p)
    return DesktopPointerMove(
        (c.first - p.first).toFloat(),
        (c.second - p.second).toFloat(),
        c.first.toFloat(),
        c.second.toFloat(),
        if (size == 0.0 || sizeBefore == 0.0) 1f else (size / sizeBefore).toFloat(),
    )
}

/**
 * One event's outcome ([DesktopTouch.observe]): the gate's [decision]; [move], the fingers' pan and
 * pinch to apply to the camera while it is captured; [drag], a tile's move, resize or grid pan; and
 * at the end ([ended], all fingers up), whether the touch [completed] (not cancelled), the tile
 * whose Fullscreen/Restore [button] it tapped, the tile whose grip it tapped ([gripTap]), the tile
 * and edge whose clipped grid's mark it tapped ([panTap]), the tile whose chip it tapped ([menu]),
 * and the tile whose body [control] it tapped.
 */
internal data class DesktopTouchStep(
    val decision: DesktopGestureDecision,
    val move: DesktopPointerMove? = null,
    val ended: Boolean = false,
    val completed: Boolean = false,
    val button: String? = null,
    val clearsFocus: Boolean = false,
    val drag: DesktopDragStep? = null,
    val gripTap: String? = null,
    val panTap: Pair<String, ClipEdge>? = null,
    val menu: String? = null,
    val control: Pair<String, TileControl>? = null,
    /** It ended as a tap: one finger that went down and up within the slop. */
    val tap: Boolean = false,
)

/**
 * A tile's drag in one event: by its focused title (a move), its grip ([resize]) or a clipped
 * grid's mark ([pan]). It [started] once its finger left the slop, and moved [dx], [dy] pixels (the
 * first time, past the slop, as Compose's drag reports it) to ([x], [y]) in desktop pixels; or it
 * [ended] with its finger's lift, or was [cancelled] by more fingers taking the touch or by the
 * system.
 */
internal data class DesktopDragStep(
    val tileId: String,
    val resize: Boolean,
    val pan: Boolean = false,
    val started: Boolean = false,
    val dx: Float = 0f,
    val dy: Float = 0f,
    val x: Float = 0f,
    val y: Float = 0f,
    val ended: Boolean = false,
    val cancelled: Boolean = false,
)

/** Vertical drag distance in dp that doubles or halves zoom during one-finger zoom. */
internal const val ONE_FINGER_ZOOM_DOUBLE_DP = 150f

/** Maximum distance in dp between Tap 1 and Tap 2 for one-finger zoom. */
internal const val ONE_FINGER_ZOOM_SLOP_DP = 48f

/**
 * Parameters for a one-finger tap-and-drag zoom armed on the second press: the fixed screen focal
 * point ([focalX], [focalY]) in desktop pixels and the vertical drag distance ([doubleDistance], in
 * pixels) that doubles or halves zoom.
 */
internal data class OneFingerZoom(
    val focalX: Float,
    val focalY: Float,
    val doubleDistance: Float,
)

/**
 * Returns the multiplicative zoom factor for a vertical drag of [deltaY] pixels during one-finger
 * zoom, where positive [deltaY] (dragging down) zooms in and negative [deltaY] (dragging up) zooms
 * out, doubling or halving every [doubleDistance] pixels.
 */
internal fun oneFingerZoomScale(deltaY: Float, doubleDistance: Float): Float {
    if (!deltaY.isFinite() || !doubleDistance.isFinite() || doubleDistance <= 0f) return 1f
    val exponent = (deltaY / doubleDistance).coerceIn(-10f, 10f)
    return 2.0.pow(exponent.toDouble()).toFloat()
}

/**
 * One touch sequence on the desktop, from the first finger down to the last up, as
 * [DesktopGestureGate] decides it. The touch has moved once any finger is more than [slop] pixels
 * from where the first came down. While the desktop captures the touch, every event's pan and pinch
 * moves the camera, except the event that starts a capture of several fingers, whose newest finger
 * would make the camera jump.
 *
 * When armed with [oneFingerZoom] after a qualifying tap, a single finger's vertical-dominant drag
 * past [slop] captures the touch for the desktop and smoothly scales the camera about the focal
 * point (dragging down zooms in, dragging up zooms out). A horizontal drag, a lift within slop, or
 * a second finger before latching disarms it; a second finger after latching transitions cleanly to
 * standard multi-finger pan and pinch from the next event without a jump.
 *
 * A title's Fullscreen or Restore button acts on a tap that comes down and goes up on it, as a
 * click does. So do its chip and a control in a tile's body, even on an unfocused tile's first tap,
 * which also focuses the tile. A pane's Live button is the exception: on an unfocused tile, that
 * tap only focuses. A first tap on a tile's terminal content only focuses the tile. A first finger
 * on the focused tile's title or grip drags it once the finger leaves the slop. On a mark of the
 * focused tile's clipped grid, the finger pans that grid, and a tap there jumps. A drag or a pan
 * lasts until a second finger blocks it or the desktop takes the touch. Only the focused tile has a
 * grip or marks ([desktopTarget]).
 */
internal class DesktopTouch(
    private val focused: String?,
    private val slop: Float,
    oneFingerZoom: OneFingerZoom? = null,
) {
    private val gate = DesktopGestureGate(focused)
    private var drag: DesktopDragStep? = null
    private var dragging: DesktopPointer? = null
    private var down: DesktopPointer? = null
    private var previous = emptyList<DesktopPointer>()
    private var moved = false
    private var fingers = 0
    private var button: String? = null
    private var chip: String? = null
    private var control: Pair<String, TileControl>? = null
    private var grip: String? = null
    private var mark: Pair<String, ClipEdge>? = null
    private var zoomCandidate: OneFingerZoom? = oneFingerZoom
    private var zooming = false
    private var ended = false

    /**
     * The desktop takes the touch from its next event, as a pinch on the focused terminal hands it
     * over.
     */
    fun takeForDesktop() {
        disarmOneFingerZoom()
        gate.take()
    }

    /**
     * Disarms a pending one-finger zoom before it latches, such as when a long-press selection,
     * held mouse drag, or edge peek claims the touch first.
     */
    fun disarmOneFingerZoom() {
        if (!zooming) zoomCandidate = null
    }

    /** Whether the desktop has captured the touch: the camera follows it. */
    var capturing = false
        private set

    /**
     * An event: [pressed] the fingers still down, [all] every finger in it (with one going up),
     * [hit] what a finger is on. [cancelled] when the system took the touch away.
     */
    fun observe(
        pressed: List<DesktopPointer>,
        all: List<DesktopPointer>,
        hit: (DesktopPointer) -> DesktopHit,
        cancelled: Boolean = false,
    ): DesktopTouchStep {
        check(!ended) { "the touch has ended" }
        val first =
            down
                ?: pressed.firstOrNull()?.also { lead ->
                    down = lead
                    val on =
                        hit(lead).also {
                            if (it.button) button = it.target.tileId
                            if (it.chip) chip = it.target.tileId
                            control =
                                it.target.tileId?.let { id ->
                                    it.control?.let { tapped -> id to tapped }
                                }
                        }
                    val target = on.target
                    if (target.chrome == DesktopChrome.GRIP) grip = target.tileId
                    if (target.chrome == DesktopChrome.PAN) mark = target.tileId!! to on.edge!!
                    drag =
                        target.tileId?.let { id ->
                            when {
                                target.chrome == DesktopChrome.GRIP ->
                                    DesktopDragStep(id, resize = true)
                                target.chrome == DesktopChrome.PAN ->
                                    DesktopDragStep(id, resize = false, pan = true)
                                target.chrome == DesktopChrome.TITLE && id == focused ->
                                    DesktopDragStep(id, resize = false)
                                else -> null
                            }
                        }
                }
        if (first != null && all.any { hypot(it.x - first.x, it.y - first.y) > slop }) moved = true
        fingers = maxOf(fingers, pressed.size)
        var transitionedFromZoom = false
        val candidate = zoomCandidate
        if (candidate != null) {
            if (!zooming) {
                if (cancelled || all.size > 1) {
                    zoomCandidate = null
                } else if (pressed.size == 1) {
                    val finger = pressed.first()
                    val dx = finger.x - first!!.x
                    val dy = finger.y - first.y
                    if (hypot(dx, dy) > slop) {
                        if (abs(dy) >= abs(dx)) {
                            zooming = true
                            gate.take()
                        } else {
                            zoomCandidate = null
                        }
                    }
                }
            } else if (cancelled || pressed.size != 1 || pressed.first().id != first!!.id) {
                zooming = false
                zoomCandidate = null
                transitionedFromZoom = true
            }
        }
        val hits = pressed.map { it to hit(it) }
        val decision =
            gate.observe(
                hits.map { (p, h) -> p.id to h.target.tileId },
                moved,
                hits
                    .filter { it.second.target.chrome == DesktopChrome.TITLE }
                    .mapTo(HashSet()) { it.first.id },
                hits
                    .filter { it.second.target.chrome in FIRST_TOUCH_CHROME }
                    .mapTo(HashSet()) { it.first.id },
            )
        if (decision.captureStarted) capturing = true
        val move =
            when {
                zooming -> {
                    val activeZoom = zoomCandidate!!
                    val finger = pressed.first()
                    val deltaY =
                        if (decision.captureStarted) {
                            val dx = finger.x - first!!.x
                            val dy = finger.y - first.y
                            val distance = hypot(dx, dy)
                            dy * ((distance - slop) / distance)
                        } else {
                            finger.y - previous.single().y
                        }
                    if (deltaY == 0f) null
                    else
                        DesktopPointerMove(
                            0f,
                            0f,
                            activeZoom.focalX,
                            activeZoom.focalY,
                            oneFingerZoomScale(deltaY, activeZoom.doubleDistance),
                        )
                }
                transitionedFromZoom -> null
                capturing &&
                    pressed.isNotEmpty() &&
                    (!decision.captureStarted || pressed.size == 1) ->
                    desktopPointerMove(previous, pressed)
                else -> null
            }
        previous = pressed
        val dragged = first?.let { dragOf(it, pressed, decision.mode, cancelled) }
        if (pressed.isNotEmpty() && !cancelled)
            return DesktopTouchStep(decision, move, drag = dragged)
        ended = true
        val completed = !cancelled
        // A click is one finger that came down and went up on the same tile's button without
        // moving. A grip tap is
        // such a tap on the tile's grip, and a double tap there matches another tmux client's size.
        val upOn = if (completed && !moved && fingers == 1) all.singleOrNull()?.let(hit) else null
        val clicked = button?.takeIf { upOn?.button == true && upOn.target.tileId == it }
        val gripped = grip?.takeIf {
            upOn?.target?.chrome == DesktopChrome.GRIP && upOn.target.tileId == it
        }
        val panned = mark?.takeIf { upOn?.target == DesktopTarget(it.first, DesktopChrome.PAN) }
        val menu = chip?.takeIf { upOn?.chip == true && upOn.target.tileId == it }
        // Live sits over a scrolled-back pane's content, where a focusing tap lands: on another
        // tile it only focuses.
        val acted = control?.takeIf { (id, tapped) ->
            upOn?.control == tapped &&
                upOn.target.tileId == id &&
                (id == focused || tapped.action != TileAction.LIVE)
        }
        return DesktopTouchStep(
            decision,
            move,
            ended = true,
            completed = completed,
            button = clicked,
            clearsFocus = completed && gate.clearsFocus(),
            drag = dragged,
            gripTap = gripped,
            panTap = panned,
            menu = menu,
            control = acted,
            tap = completed && !moved && fingers == 1,
        )
    }

    /**
     * The drag's step this event: its first finger at [first] down, [pressed] the fingers down now.
     */
    private fun dragOf(
        first: DesktopPointer,
        pressed: List<DesktopPointer>,
        mode: DesktopGestureMode,
        cancelled: Boolean,
    ): DesktopDragStep? {
        val candidate = drag ?: return null
        val finger = pressed.firstOrNull { it.id == first.id }
        val taken =
            cancelled || mode == DesktopGestureMode.BLOCKED || mode == DesktopGestureMode.DESKTOP
        val at = dragging
        if (taken || finger == null) {
            drag = null
            dragging = null
            return at?.let { candidate.copy(ended = !taken, cancelled = taken) }
        }
        if (at != null) {
            dragging = finger
            return candidate.copy(
                dx = finger.x - at.x,
                dy = finger.y - at.y,
                x = finger.x,
                y = finger.y,
            )
        }
        val dx = finger.x - first.x
        val dy = finger.y - first.y
        val distance = hypot(dx, dy)
        if (distance <= slop) return null
        dragging = finger
        val past = (distance - slop) / distance
        return candidate.copy(
            started = true,
            dx = dx * past,
            dy = dy * past,
            x = finger.x,
            y = finger.y,
        )
    }
}
