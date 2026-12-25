package com.tntmux.terminal.gl

import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * The text size [TerminalFontGeometry] measures its ratios at, and [terminalCellAdvance] its cells.
 * A power of two, so scaling either way gives bit-identical floats.
 */
internal const val GEOMETRY_REFERENCE_PX = 128f

/**
 * How close to a whole number of pixels a cell height must be to count as one. Far below anything
 * visible, and above the float error of [TerminalFontGeometry.wholePixelFont].
 */
internal const val WHOLE_PIXEL_SLACK = 1e-3f

/** One reference paint per drawing thread, reset from the measured paint on each use. */
private val referencePaint = ThreadLocal.withInitial { Paint() }

/**
 * A cell's advance measured the way the grid measures its cell width: for a linear paint, at
 * [GEOMETRY_REFERENCE_PX] and scaled to the paint's size. Some renderers round measureText to the
 * nearest whole pixel even for linear text with hinting off (Android 14 on a Pixel 5 and
 * Robolectric do; Android 16 on a Pixel 11 doesn't). Measured at the paint's own fractional size
 * there, a glyph comes out up to ~11% wider than its cell, and must be squeezed and drawn on its
 * own. Measured this way, a glyph of the grid's own typeface fits its cell exactly at any size.
 * Wider glyphs (CJK, emoji, and fallback symbols) still measure wider.
 */
internal fun terminalCellAdvance(paint: Paint, text: CharArray, start: Int, count: Int): Float {
    if (!paint.isLinearText) return paint.measureText(text, start, count)
    val reference = referencePaint.get()!!
    reference.set(paint)
    reference.textSize = GEOMETRY_REFERENCE_PX
    return reference.measureText(text, start, count) * paint.textSize / GEOMETRY_REFERENCE_PX
}

/** Fractional geometry shared by window fitting and the fixed-grid renderer. */
class TerminalFontGeometry(typeface: Typeface) {
    private val reference =
        TextPaint().apply {
            this.typeface = typeface
            textSize = GEOMETRY_REFERENCE_PX
            isAntiAlias = true
            isSubpixelText = true
            isLinearText = true
        }
    private val widthRatio = reference.measureText("M") / reference.textSize
    private val heightRatio =
        (reference.fontMetrics.descent - reference.fontMetrics.ascent) / reference.textSize
    private val baselineRatio = -reference.fontMetrics.ascent / reference.textSize

    fun cellWidth(fontPixels: Float): Float = widthRatio * fontPixels

    /**
     * Exactly a whole number of pixels when within [WHOLE_PIXEL_SLACK] of one, so rows sit at
     * whole-pixel offsets.
     */
    fun cellHeight(fontPixels: Float): Float {
        val height = heightRatio * fontPixels
        val whole = height.roundToInt().toFloat()
        return if (abs(height - whole) <= WHOLE_PIXEL_SLACK) whole else height
    }

    fun baseline(fontPixels: Float): Float = baselineRatio * fontPixels

    /**
     * The largest size at or below [fontPixels] whose cell is a whole number of pixels tall
     * (docs/rendering.md, "Row heights"), or [fontPixels] while a cell is under one. Every row then
     * draws at the same sub-pixel phase, so a row looks the same at any row.
     */
    fun wholePixelFont(fontPixels: Float): Float {
        // The snapped height, so a size that cellHeight already counts as whole stays as it is.
        val height = floor(cellHeight(fontPixels))
        return if (height < 1f) fontPixels else minOf(fontPixels, height / heightRatio)
    }
}
