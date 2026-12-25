/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.connectbot.terminal

import android.graphics.Paint
import android.graphics.Path
import android.text.TextPaint
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.layout
import com.tntmux.terminal.gl.drawCellBackground
import com.tntmux.terminal.gl.drawTerminalGlyphRuns

// The Canvas reference renderer: upstream Terminal.kt's row painter, with TNTmux's changes, which
// the build leaves out. TerminalGlOracle.kt compares the GL renderer's pixels with it.

private val CURLY_UNDERLINE_PATH = ThreadLocal.withInitial { Path() }
private const val CURLY_UNDERLINE_CYCLES_PER_CHAR = 2f
private const val CURLY_UNDERLINE_AMPLITUDE = 1.5f
private const val DOUBLE_UNDERLINE_SPACING = 2f

internal fun DrawScope.drawLine(
    line: TerminalLine,
    row: Int,
    charWidth: Float,
    charHeight: Float,
    charBaseline: Float,
    textPaint: TextPaint,
    underlinePaint: Paint,
    defaultFg: Color,
    defaultBg: Color,
    selectionManager: SelectionManager?,
    autoDetectUrls: Boolean = false,
    hyperlinkMask: BooleanArray? = null,
    selectionBackgroundColor: Color = Color.Unspecified,
    selectionForegroundColor: Color = Color.Unspecified,
    backgroundsOnly: Boolean? = null,
    aboveLine: TerminalLine? = null,
    belowLine: TerminalLine? = null,
    shapedLine: ShapedLine? = null,
    selectionRow: Int = row,
) {
    // Standalone callers need the same final-pixel effect as a complete terminal.
    if (backgroundsOnly == null) {
        fun drawPasses() {
            for (backgrounds in listOf(true, false)) {
                drawLine(
                    line,
                    row,
                    charWidth,
                    charHeight,
                    charBaseline,
                    textPaint,
                    underlinePaint,
                    defaultFg,
                    defaultBg,
                    selectionManager,
                    autoDetectUrls,
                    hyperlinkMask,
                    selectionBackgroundColor,
                    selectionForegroundColor,
                    backgrounds,
                    aboveLine,
                    belowLine,
                    shapedLine,
                    selectionRow,
                )
            }
        }
        if (
            selectionManager?.selectionRange != null &&
                inverseSelection(selectionBackgroundColor, selectionForegroundColor)
        ) {
            val inversion = TerminalInversion()
            inversion.selectLine(
                line,
                row,
                selectionRow,
                selectionManager,
                shapedLine ?: (textPaint as? TerminalTextPaint)?.layout(line.cells, charWidth),
                charWidth,
                charHeight,
            )
            inversion.draw(drawContext.canvas.nativeCanvas) { drawPasses() }
        } else {
            drawPasses()
        }
        return
    }
    val y = row * charHeight
    val cells = line.cells
    val shaped = shapedLine ?: (textPaint as? TerminalTextPaint)?.layout(cells, charWidth)
    // Observe selection once per row when inactive, not once per terminal cell.
    val activeSelection = selectionManager?.takeIf {
        it.selectionRange != null &&
            !inverseSelection(selectionBackgroundColor, selectionForegroundColor)
    }
    if (backgroundsOnly) {
        val behindBackground = line.images.filter { it.z < -1_073_741_824 }
        if (behindBackground.isNotEmpty()) {
            drawCellBackground(defaultBg, 0f, cells.size * charWidth, y, (row + 1) * charHeight)
            behindBackground.forEach {
                it.draw(drawContext.canvas.nativeCanvas, row, charWidth, charHeight)
            }
        }
        // Coalesce adjacent backgrounds so a plain row needs a single rectangle.
        var runColor = Color.Unspecified
        var runStart = 0f
        var runEnd = 0f
        var runVisible = true
        for (visualCol in 0 until cells.size) {
            val col = shaped?.logicalColumn(visualCol) ?: visualCol
            val width = cells.width(col)
            if (width == 0) continue
            val selected =
                activeSelection?.let {
                    it.isCellSelected(selectionRow, col, line) ||
                        (width == 2 && it.isCellSelected(selectionRow, col + 1, line))
                } == true
            val color =
                if (selected) {
                    selectionBackgroundColor.takeUnless { it == Color.Unspecified }
                        ?: Color(0xFFB3D7FF)
                } else if (cells.flags(col) and 32 != 0) {
                    cells.foreground(col)
                } else {
                    cells.background(col)
                }
            val x = visualCol * charWidth
            val visible =
                behindBackground.isEmpty() ||
                    selected ||
                    cells.flags(col) and 32 != 0 ||
                    cells.flags(col) and CellData.DEFAULT_BACKGROUND == 0
            if (color != runColor || visible != runVisible) {
                if (runEnd > runStart && runVisible)
                    drawCellBackground(runColor, runStart, runEnd, y, (row + 1) * charHeight)
                runColor = color
                runStart = x
                runVisible = visible
            }
            runEnd = (visualCol + width) * charWidth
        }
        if (runEnd > runStart && runVisible)
            drawCellBackground(runColor, runStart, runEnd, y, (row + 1) * charHeight)
        return
    }
    val canvas = drawContext.canvas.nativeCanvas
    // A plain row draws its glyphs in runs, not one call per cell (TerminalRunGlyphs.kt).
    if (
        drawTerminalGlyphRuns(
            canvas,
            line,
            y + charBaseline,
            charWidth,
            textPaint,
            shaped,
            activeSelection != null,
            hyperlinkMask,
            autoDetectUrls,
            row,
            charHeight,
            aboveLine,
            belowLine,
        )
    ) {
        return
    }
    shaped?.prepareDraw(canvas)
    line.images
        .filter { it.z in -1_073_741_824 until 0 }
        .forEach { it.draw(canvas, row, charWidth, charHeight) }
    textPaint.isUnderlineText = false
    textPaint.isStrikeThruText = false
    var paintedColor = Color.Unspecified
    var paintedStyle = -1
    for (col in 0 until cells.size) {
        val width = cells.width(col)
        if (width == 0) continue
        val x = (shaped?.visualColumn(col) ?: col) * charWidth
        val flags = cells.flags(col)
        val underline = (flags ushr 1) and 3
        val cellWidth = charWidth * width
        val isSelected =
            activeSelection?.let {
                it.isCellSelected(selectionRow, col, line) ||
                    (width == 2 && it.isCellSelected(selectionRow, col + 1, line))
            } == true
        val reversed = flags and 32 != 0
        val fg =
            if (isSelected) {
                selectionForegroundColor.takeUnless { it == Color.Unspecified } ?: Color.Black
            } else if (reversed) {
                cells.background(col)
            } else {
                cells.foreground(col)
            }
        val hyperlink =
            hyperlinkMask?.getOrNull(col) ?: (line.getHyperlinkUrlAt(col, autoDetectUrls) != null)
        if (!cells.blank(col) && !cells.placeholder(col)) {
            if (fg != paintedColor) {
                textPaint.color = fg.toArgb()
                paintedColor = fg
            }
            val style = flags and 9
            if (style != paintedStyle) {
                textPaint.isFakeBoldText = flags and 1 != 0
                textPaint.textSkewX = if (flags and 8 != 0) -0.25f else 0f
                paintedStyle = style
            }
            val box = cells.boxCharacter(col)
            if (box != null) {
                val renderer = (textPaint as? TerminalTextPaint)?.boxDrawing ?: TerminalBoxDrawing()
                fun dashKind(ch: Char?, horizontal: Boolean): Int =
                    when (ch?.code) {
                        in if (horizontal) 0x254C..0x254D else 0x254E..0x254F -> 1
                        in if (horizontal) 0x2504..0x2505 else 0x2506..0x2507 -> 2
                        in if (horizontal) 0x2508..0x2509 else 0x250A..0x250B -> 3
                        else -> 0
                    }
                val neighboringDashes =
                    dashKind(cells.boxCharacter(col - 1), true) or
                        (dashKind(cells.boxCharacter(col + 1), true) shl 2) or
                        (dashKind(aboveLine?.cells?.boxCharacter(col), false) shl 4) or
                        (dashKind(belowLine?.cells?.boxCharacter(col), false) shl 6)
                renderer.draw(
                    canvas,
                    box,
                    x,
                    y,
                    cellWidth,
                    charHeight,
                    fg.toArgb(),
                    textPaint.textSize,
                    neighboringDashes,
                    right = ((shaped?.visualColumn(col) ?: col) + width) * charWidth,
                    bottom = (row + 1) * charHeight,
                )
            } else {
                if (
                    shaped == null ||
                        android.os.Build.VERSION.SDK_INT < 31 ||
                        !shaped.drawCell(canvas, col, y + charBaseline, textPaint, charWidth, width)
                ) {
                    cells.draw(canvas, col, x, y + charBaseline, textPaint, cellWidth)
                }
            }
        }
        if (underline != 0 || hyperlink || flags and 128 != 0) underlinePaint.color = fg.toArgb()
        if (underline == 1 || hyperlink) {
            canvas.drawLine(
                x,
                y + charBaseline + 2f,
                x + cellWidth,
                y + charBaseline + 2f,
                underlinePaint,
            )
        }
        if (flags and 128 != 0) {
            val strikeY = y + charBaseline + textPaint.fontMetrics.ascent * 0.35f
            canvas.drawLine(x, strikeY, x + cellWidth, strikeY, underlinePaint)
        }
        if (underline == 2) {
            drawDoubleUnderline(x, y + charBaseline, cellWidth, fg, underlinePaint)
        }
        if (underline == 3) {
            drawCurlyUnderline(x, y + charBaseline, cellWidth, charWidth, fg, underlinePaint)
        }
    }
    line.images.filter { it.z >= 0 }.forEach { it.draw(canvas, row, charWidth, charHeight) }
}

/**
 * Draw a double underline (two parallel lines).
 *
 * @param x Start x position
 * @param y Baseline y position
 * @param width Width to draw the underline
 * @param color Color of the underline
 */
private fun DrawScope.drawDoubleUnderline(
    x: Float,
    y: Float,
    width: Float,
    color: Color,
    paint: Paint,
) {
    paint.color = color.toArgb()

    val baseY = y + 2f
    val canvas = drawContext.canvas.nativeCanvas

    // Draw first line
    canvas.drawLine(x, baseY, x + width, baseY, paint)

    // Draw second line below the first
    canvas.drawLine(
        x,
        baseY + DOUBLE_UNDERLINE_SPACING,
        x + width,
        baseY + DOUBLE_UNDERLINE_SPACING,
        paint,
    )
}

/**
 * Draw a curly/zigzag underline pattern (like spell-check underlines). The pattern repeats
 * seamlessly across characters by aligning with the character grid. Each character starts at the
 * same phase (top of wave) ensuring perfect continuity.
 *
 * @param x Start x position
 * @param y Baseline y position
 * @param width Width to draw the underline
 * @param charWidth Base character width (used to calculate wavelength)
 * @param color Color of the underline
 */
private fun DrawScope.drawCurlyUnderline(
    x: Float,
    y: Float,
    width: Float,
    charWidth: Float,
    color: Color,
    paint: Paint,
) {
    val path = CURLY_UNDERLINE_PATH.get()!!.apply { reset() }
    val wavelength = charWidth / CURLY_UNDERLINE_CYCLES_PER_CHAR
    val amplitude = CURLY_UNDERLINE_AMPLITUDE
    val halfWave = wavelength / 2

    val baseY = y + 3f

    // Start at the top of the wave (phase = 0)
    path.moveTo(x, baseY - amplitude)

    // Draw zigzag pattern across the width
    var currentX = x
    var goingDown = true // Start by going down from the top

    while (currentX < x + width) {
        currentX += halfWave
        if (currentX > x + width) {
            currentX = x + width
        }

        val nextY = if (goingDown) baseY + amplitude else baseY - amplitude
        path.lineTo(currentX, nextY)

        goingDown = !goingDown
    }

    // Draw the path
    paint.color = color.toArgb()
    drawContext.canvas.nativeCanvas.drawPath(
        path,
        paint,
    )
}
