package com.tntmux.feature.desktop

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The empty desktop's menu target as it shows, a shimmering circular tap target: a ring over a soft
 * fill with the menu's three lines in its middle, a glint sweeping round the ring and a glow
 * breathing behind it. It grows in, shrinks away when dismissed and swells as it opens the menu. It
 * sits on the desktop's background, which is dark in both themes, so it is drawn in the dark
 * scheme's primary color, whatever the theme. A small view of its own, animated only while it
 * shows: the GL desktop doesn't redraw for it, and once it is gone nothing runs. Takes no touches
 * (the desktop decides them) and isn't read aloud (the desktop's node offers the menu).
 */
internal class DesktopMenuTargetView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val ringRadius = RING_DP * density
    private val glowRadius = (RING_DP + GLOW_DP) * density

    /** The view's side: the ring and its glow. */
    val side: Int = (2 * glowRadius).roundToInt()
    private val primary = DesktopPalette.DARK.primary
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = withAlpha(primary, .16f) }
    private val ring =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2 * density
            color = primary
        }
    private val glint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3 * density
            strokeCap = Paint.Cap.ROUND
        }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val lines =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2 * density
            strokeCap = Paint.Cap.ROUND
            color = primary
        }
    private val turn = Matrix()
    // The glint: a bright arc with a fading tail, turned round the ring.
    private val sweep =
        SweepGradient(
            side / 2f,
            side / 2f,
            intArrayOf(
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                withAlpha(Color.WHITE, .9f),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, .72f, .92f, 1f),
        )
    // Where the glint is round the ring, and the glow's breath, each 0 to 1.
    private var phase = 0f
    private var breath = 0f
    private var shimmer: ValueAnimator? = null

    /** Whether it shows (or is still going). */
    val showing: Boolean
        get() = visibility == VISIBLE

    init {
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        isFocusable = false
        val center = side / 2f
        // A halo just outside the ring, fading out.
        glow.shader =
            RadialGradient(
                center,
                center,
                glowRadius,
                intArrayOf(
                    Color.TRANSPARENT,
                    withAlpha(primary, .5f),
                    Color.TRANSPARENT,
                ),
                floatArrayOf(.8f * ringRadius / glowRadius, ringRadius / glowRadius, 1f),
                Shader.TileMode.CLAMP,
            )
        glint.shader = sweep
    }

    /**
     * Shows it centered on ([x], [y]) in its parent's content: it grows in, then shimmers until it
     * goes.
     */
    fun show(x: Float, y: Float) {
        animate().cancel()
        stopShimmer()
        translationX = x - side / 2f
        translationY = y - side / 2f
        pivotX = side / 2f
        pivotY = side / 2f
        scaleX = .6f
        scaleY = .6f
        alpha = 0f
        visibility = VISIBLE
        animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(APPEAR_MILLIS)
            .setInterpolator(OvershootInterpolator(1.6f))
            .withEndAction(null)
            .start()
        // With animations off (the system's setting), it shows still.
        if (ValueAnimator.areAnimatorsEnabled())
            shimmer =
                ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = SHIMMER_MILLIS
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        phase = it.animatedValue as Float
                        breath =
                            ((sin(2 * PI * (it.currentPlayTime % BREATH_MILLIS) / BREATH_MILLIS) +
                                    1) / 2)
                                .toFloat()
                        invalidate()
                    }
                    start()
                }
    }

    /**
     * Takes it away: shrinking and fading when dismissed, or swelling as it fades when it [opens]
     * the menu.
     */
    fun hide(opens: Boolean) {
        if (!showing) return
        val scale = if (opens) 1.4f else .85f
        animate().cancel()
        animate()
            .scaleX(scale)
            .scaleY(scale)
            .alpha(0f)
            .setDuration(if (opens) OPEN_MILLIS else DISMISS_MILLIS)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                visibility = GONE
                stopShimmer()
            }
            .start()
    }

    /** Gone at once, with nothing left running (the desktop's release). */
    fun clear() {
        animate().cancel()
        stopShimmer()
        visibility = GONE
    }

    private fun stopShimmer() {
        shimmer?.cancel()
        shimmer = null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(side, side)

    override fun onDraw(canvas: Canvas) {
        val c = side / 2f
        glow.alpha = (140 + 115 * breath).roundToInt()
        canvas.drawCircle(c, c, glowRadius, glow)
        canvas.drawCircle(c, c, ringRadius, fill)
        canvas.drawCircle(c, c, ringRadius, ring)
        turn.setRotate(phase * 360f, c, c)
        sweep.setLocalMatrix(turn)
        canvas.drawCircle(c, c, ringRadius, glint)
        // The menu's three lines.
        val half = 7 * density
        for (row in -1..1) {
            val y = c + row * 5 * density
            canvas.drawLine(c - half, y, c + half, y, lines)
        }
    }

    internal companion object {
        const val RING_DP = 28f
        const val GLOW_DP = 14f
        const val APPEAR_MILLIS = 220L
        const val DISMISS_MILLIS = 160L
        const val OPEN_MILLIS = 200L
        const val SHIMMER_MILLIS = 1_400L
        const val BREATH_MILLIS = 2_000L

        private fun withAlpha(color: Int, alpha: Float): Int =
            ((alpha * 255).roundToInt() shl 24) or (color and 0xFFFFFF)
    }
}
