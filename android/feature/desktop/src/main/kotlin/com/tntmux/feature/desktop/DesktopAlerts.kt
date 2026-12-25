package com.tntmux.feature.desktop

import android.content.Context
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** Shows workspace errors and the notification banner above the extra keys and keyboard. */
internal class DesktopAlerts(
    context: Context,
    palette: DesktopPalette,
    private val extraKeys: View,
    enableNotifications: () -> Unit,
) : LinearLayout(context) {
    private val errorLine = line(palette.errorContainer, palette.onErrorContainer)
    private val bannerLine = line(palette.surface, palette.onSurface)
    var stripHeight = 0
        private set

    var extraKeysRoom = 0
        private set

    init {
        orientation = VERTICAL
        visibility = GONE
        addView(errorLine)
        addView(bannerLine)
        bannerLine.setOnClickListener { enableNotifications() }
    }

    private fun line(background: Int, foreground: Int) =
        TextView(context).apply {
            setBackgroundColor(background)
            setTextColor(foreground)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            val pad = (8 * resources.displayMetrics.density).roundToInt()
            setPadding(pad, pad, pad, pad)
            visibility = GONE
        }

    /** Updates both lines and reports whether the strip needs a different height at [width]. */
    fun show(error: String?, banner: String?, width: Int): Boolean {
        errorLine.text = error
        errorLine.visibility = if (error != null) VISIBLE else GONE
        bannerLine.text = banner
        bannerLine.visibility = if (banner != null) VISIBLE else GONE
        visibility = if (error != null || banner != null) VISIBLE else GONE
        val height =
            if (visibility == GONE) 0
            else {
                measure(
                    MeasureSpec.makeMeasureSpec(width.coerceAtLeast(0), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
                measuredHeight
            }
        if (height == stripHeight) return false
        stripHeight = height
        return true
    }

    /** Places the key row above the keyboard and the alerts above them both. */
    fun reserve(rowHeight: Int, keyboardHeight: Int) {
        extraKeysRoom = rowHeight
        val keys = extraKeys.layoutParams as FrameLayout.LayoutParams
        if (keys.bottomMargin != keyboardHeight) {
            keys.bottomMargin = keyboardHeight
            extraKeys.layoutParams = keys
        }
        val strip = layoutParams as FrameLayout.LayoutParams
        if (strip.bottomMargin != rowHeight + keyboardHeight) {
            strip.bottomMargin = rowHeight + keyboardHeight
            layoutParams = strip
        }
    }

    fun desktopHeight(surfaceHeight: Int, keyboardHeight: Int, rowHeight: Int) =
        (surfaceHeight - keyboardHeight - rowHeight - stripHeight).coerceAtLeast(0)
}
