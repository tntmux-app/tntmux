package com.tntmux.feature.desktop

import com.tntmux.core.model.DesktopViewport
import kotlin.math.abs

/** Reveal the same word target the grid pan used, with the renderer's pixel coordinates. */
internal fun DesktopViewport.followingContext(
    cursor: PixelRect,
    target: PixelRect,
    width: Int,
    height: Int,
    density: Float,
    tile: PixelRect,
    mode: CursorFollowMode,
): DesktopViewport? {
    if (width <= 0 || height <= 0) return null
    fun axis(
        c: Int,
        cs: Int,
        t: Int,
        ts: Int,
        room: Int,
        edge: Int,
        extent: Int,
        center: Boolean,
    ): Float =
        followOffset(
            c.toFloat(),
            (c + cs).toFloat(),
            t.toFloat(),
            (t + ts).toFloat(),
            room.toFloat(),
            minOf(edge, edge + extent - room).toFloat(),
            maxOf(edge, edge + extent - room).toFloat(),
            center,
        )
    val dx =
        axis(
            cursor.left,
            cursor.width,
            target.left,
            target.width,
            width,
            tile.left,
            tile.width,
            mode == CursorFollowMode.CENTER,
        )
    val dy =
        axis(
            cursor.top,
            cursor.height,
            target.top,
            target.height,
            height,
            tile.top,
            tile.height,
            false,
        )
    if (abs(dx) < 1 && abs(dy) < 1) return null
    return copy(x = x + dx / (zoom * density), y = y + dy / (zoom * density))
}

/** A resize grip's touch square in its tile's bottom-right corner. */
internal const val GRIP_TOUCH_DP = 48f

/** The width of the title bar's Fullscreen or Restore button, at the bar's end. */
internal const val FULLSCREEN_BUTTON_DP = 48f

/** A tile's title, its resize grip, or a clipped grid's edge mark, which pans it ([PAN]). */
internal enum class DesktopChrome {
    TITLE,
    GRIP,
    PAN,
}

/**
 * Chrome that a first finger takes before anything else: a grip resizes, and a mark pans. Only the
 * focused tile has them, because on other tiles they would be too easy to hit while panning.
 */
internal val FIRST_TOUCH_CHROME = setOf(DesktopChrome.GRIP, DesktopChrome.PAN)

/**
 * The tile's terminal under a clipped grid's mark or resize grip, as a selection's handle there
 * takes it before either.
 */
internal fun DesktopTarget.beneathMark(): DesktopTarget =
    if (chrome in FIRST_TOUCH_CHROME) DesktopTarget(tileId) else this

internal data class DesktopTarget(val tileId: String?, val chrome: DesktopChrome? = null)

/**
 * The topmost tile under a desktop pixel and the chrome it hit, in back-to-front [rects]: the top
 * [bar] pixels are its title (it scales with the zoom, [titleBarScale]) and, on the [focused] tile
 * alone, the bottom-right [grip] square its resize grip, which stays a fixed screen size at every
 * zoom.
 */
internal fun desktopTarget(
    rects: List<Pair<String, PixelRect>>,
    x: Float,
    y: Float,
    bar: Float,
    grip: Float,
    focused: String?,
): DesktopTarget {
    val (id, rect) =
        rects.lastOrNull { (_, rect) ->
            x >= rect.left &&
                x < rect.left + rect.width &&
                y >= rect.top &&
                y < rect.top + rect.height
        } ?: return DesktopTarget(null)
    return DesktopTarget(
        id,
        when {
            y - rect.top < bar -> DesktopChrome.TITLE
            id == focused &&
                x >= rect.left + rect.width - grip &&
                y >= rect.top + rect.height - grip -> DesktopChrome.GRIP
            else -> null
        },
    )
}

internal enum class DesktopGestureMode {
    TERMINAL,
    CHROME,
    GRIP,
    FOCUS_ONLY,
    BLOCKED,
    DESKTOP,
}

internal data class DesktopGestureDecision(
    val mode: DesktopGestureMode,
    val captureStarted: Boolean,
    val focusTile: String?,
)

/**
 * One instance per all-fingers-up sequence; origin ownership never follows moving tiles. A first
 * finger on a resize grip or clipped grid's mark (the focused tile's) is that chrome's drag (GRIP),
 * and on an unfocused tile's title its buttons act at once (CHROME), also focusing that tile when
 * they complete as a tap.
 */
internal class DesktopGestureGate(private val focused: String?) {
    private val origins = mutableMapOf<Long, String?>()
    private var mode = DesktopGestureMode.TERMINAL
    private var tapTarget: String? = null
    private var started = false
    private var tap = true
    private var leadChrome = false
    private var taken = false

    /** The desktop takes the touch from the next event (a pinch on the focused terminal). */
    fun take() {
        taken = true
    }

    fun observe(
        pressed: List<Pair<Long, String?>>,
        moved: Boolean,
        chrome: Set<Long>,
        grips: Set<Long> = emptySet(),
    ): DesktopGestureDecision {
        val first = origins.isEmpty()
        pressed.forEach { (id, tile) -> if (!origins.containsKey(id)) origins[id] = tile }
        // A drag from a title (the focused tile's, too) keeps a second finger from becoming a zoom.
        if (first) leadChrome = pressed.firstOrNull()?.first in chrome
        val old = mode
        if (pressed.isNotEmpty()) started = true
        if (first && pressed.size == 1) tapTarget = pressed.first().second
        if (moved || pressed.size > 1) tap = false
        if (mode != DesktopGestureMode.DESKTOP) {
            val lead = pressed.firstOrNull()
            mode =
                when {
                    taken || pressed.size >= 3 -> DesktopGestureMode.DESKTOP
                    first && lead != null && lead.first in grips -> DesktopGestureMode.GRIP
                    first && lead != null && lead.first in chrome && lead.second != focused ->
                        DesktopGestureMode.CHROME
                    first && lead != null && (focused == null || lead.second != focused) ->
                        DesktopGestureMode.FOCUS_ONLY
                    (mode == DesktopGestureMode.FOCUS_ONLY || mode == DesktopGestureMode.CHROME) &&
                        (moved || pressed.size >= 2) -> DesktopGestureMode.DESKTOP
                    pressed.size >= 2 && (mode == DesktopGestureMode.GRIP || leadChrome) ->
                        DesktopGestureMode.BLOCKED
                    // Two fingers from the focused terminal and somewhere else: the desktop's pan
                    // and zoom, as a pinch is.
                    mode == DesktopGestureMode.TERMINAL &&
                        pressed.size >= 2 &&
                        pressed.map { origins[it.first] }.distinct().size > 1 ->
                        DesktopGestureMode.DESKTOP
                    else -> mode
                }
        }
        return DesktopGestureDecision(
            mode,
            mode == DesktopGestureMode.DESKTOP && old != mode,
            // TERMINAL taps are on the focused tile itself; BLOCKED and DESKTOP are never taps.
            tapTarget.takeIf { started && pressed.isEmpty() && tap && it != focused },
        )
    }

    fun clearsFocus() = started && tap && mode == DesktopGestureMode.FOCUS_ONLY && tapTarget == null
}

/** How far beyond the fitting size an anchored text size still fits instead of clipping (1%). */
internal const val ANCHOR_FIT_SLACK = 1.01f
