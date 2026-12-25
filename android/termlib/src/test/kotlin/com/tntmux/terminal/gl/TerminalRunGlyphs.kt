package com.tntmux.terminal.gl

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.text.TextRunShaper
import android.os.Build
import android.os.LocaleList
import android.text.TextPaint
import android.util.SparseArray
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.toArgb
import java.util.WeakHashMap
import org.connectbot.terminal.PackedCells
import org.connectbot.terminal.SemanticType
import org.connectbot.terminal.ShapedLine
import org.connectbot.terminal.TerminalBoxDrawing
import org.connectbot.terminal.TerminalLine
import org.connectbot.terminal.TerminalTextPaint

/*
 * The Canvas reference's glyph pass for a plain row, in runs: one
 * Canvas.drawGlyphs per run of cells that share color, style and font, instead
 * of one drawText per cell. Each distinct cell is shaped on its own, once, so
 * no ligature or kerning can cross cells, and its glyphs are placed at exactly
 * col * charWidth plus their own offset, as drawText places them; narrow
 * fallback glyphs stay left-aligned. A run ends at every paint change and at
 * every cell drawn the per-cell way, so pixels composite in the same order as
 * the per-cell pass.
 *
 * Only rows with nothing else to draw qualify: no shaping, selection colors,
 * hyperlinks, images, or decorations. A box-drawing cell ends the run and is
 * drawn there by termlib's box renderer, as upstream's pass draws it. Other
 * rows and devices below API 31 use upstream's per-cell pass.
 */

/**
 * Draws [line]'s glyphs at [baseline] in runs and returns true, or returns false having drawn
 * nothing when the row needs upstream's per-cell pass.
 */
internal fun drawTerminalGlyphRuns(
    canvas: Canvas,
    line: TerminalLine,
    baseline: Float,
    charWidth: Float,
    paint: TextPaint,
    shaped: ShapedLine?,
    selectionColors: Boolean,
    hyperlinkMask: BooleanArray?,
    autoDetectUrls: Boolean,
    row: Int,
    charHeight: Float,
    above: TerminalLine?,
    below: TerminalLine?,
): Boolean {
    if (Build.VERSION.SDK_INT < 31) return false
    if (shaped != null || selectionColors || line.images.isNotEmpty()) return false
    // A detected-URL mask covers auto-detection; without one, only OSC 8 links count.
    if (hyperlinkMask != null) {
        if (hyperlinkMask.any { it }) return false
    } else if (autoDetectUrls) {
        return false
    }
    if (line.semanticSegments.any { it.semanticType == SemanticType.HYPERLINK }) return false
    val cells = line.cells
    for (col in 0 until cells.size) {
        val flags = cells.flags(col)
        // Underline, double/curly underline or strike-through.
        if ((flags ushr 1) and 3 != 0 || flags and 128 != 0) return false
    }
    val boxes =
        if (cells.hasBoxDrawing()) BoxCells(cells, row, charWidth, charHeight, paint, above, below)
        else null
    RowRuns.draw(canvas, cells, baseline, charWidth, paint, boxes)
    return true
}

/**
 * One shaped cell: its glyphs relative to the cell's left edge and baseline, and its advance
 * measured as the per-cell pass measures it ([terminalCellAdvance], regular and fake bold), which
 * decides whether the cell fits or is squeezed.
 */
private class CellGlyphs(
    val ids: IntArray,
    val positions: FloatArray,
    val fonts: Array<Font>,
    val advance: Float,
    val boldAdvance: Float,
)

/**
 * A cell fits when its advance is within float noise of the cell width: a monospace advance and the
 * grid's ratio-derived width can differ in the last bits, which would otherwise send every glyph
 * through a save/scale/restore by ~0.99999. Real overflows (emoji, wide fallbacks) are squeezed per
 * cell, as the per-cell pass squeezes them.
 */
private const val FIT_TOLERANCE = 1e-4f

/** Everything about a paint that changes glyph ids, positions, or rendering. */
private data class GlyphConfig(
    val typeface: Typeface?,
    val size: Float,
    val features: String?,
    val variations: String?,
    val letterSpacing: Float,
    val scaleX: Float,
    val locales: LocaleList,
    val linear: Boolean,
    val subpixel: Boolean,
    val antiAlias: Boolean,
) {
    companion object {
        fun of(paint: TextPaint) =
            GlyphConfig(
                paint.typeface,
                paint.textSize,
                paint.fontFeatureSettings,
                paint.fontVariationSettings,
                paint.letterSpacing,
                paint.textScaleX,
                paint.textLocales,
                paint.isLinearText,
                paint.isSubpixelText,
                paint.isAntiAlias,
            )
    }
}

/**
 * One terminal paint's shaped cells; each paint (typeface and size) keeps its own, so tiles never
 * evict each other.
 */
@RequiresApi(31)
private class PaintGlyphs(paint: TextPaint, val config: GlyphConfig) {
    private val shapingPaint =
        TextPaint(paint).apply {
            isFakeBoldText = false
            textSkewX = 0f
        }
    /**
     * Draws the runs. drawGlyphs ignores linear text and hints glyphs, which drawText with linear
     * text does not; with hinting off they draw the same pixels (measured), so a linear paint's
     * copy turns hinting off.
     */
    val glyphPaint = TextPaint(paint).apply { if (paint.isLinearText) hinting = Paint.HINTING_OFF }
    private val cache = SparseArray<CellGlyphs>()
    /**
     * One instance per distinct font: shaping returns a new Font object each time, and runs batch
     * by identity.
     */
    private val fonts = ArrayList<Font>()

    val full: Boolean
        get() = cache.size() >= MAX_CACHED

    fun glyphs(codePoint: Int): CellGlyphs {
        if (codePoint < 0) return UNRUNNABLE
        cache.get(codePoint)?.let {
            return it
        }
        val text = Character.toChars(codePoint)
        val shaped =
            TextRunShaper.shapeTextRun(
                text,
                0,
                text.size,
                0,
                text.size,
                0f,
                0f,
                false,
                shapingPaint,
            )
        val n = shaped.glyphCount()
        var runnable = n > 0
        if (runnable && Build.VERSION.SDK_INT >= 35) {
            for (i in 0 until n) {
                if (
                    shaped.getWeightOverride(i) != Float.MIN_VALUE ||
                        shaped.getItalicOverride(i) != Float.MIN_VALUE ||
                        shaped.getFakeBold(i) ||
                        shaped.getFakeItalic(i)
                ) {
                    runnable = false
                }
            }
        }
        val glyphs =
            if (!runnable) {
                UNRUNNABLE
            } else {
                val advance = terminalCellAdvance(shapingPaint, text, 0, text.size)
                shapingPaint.isFakeBoldText = true
                val boldAdvance = terminalCellAdvance(shapingPaint, text, 0, text.size)
                shapingPaint.isFakeBoldText = false
                CellGlyphs(
                    IntArray(n) { shaped.getGlyphId(it) },
                    FloatArray(n * 2) {
                        if (it % 2 == 0) shaped.getGlyphX(it / 2) else shaped.getGlyphY(it / 2)
                    },
                    Array(n) { canonical(shaped.getFont(it)) },
                    advance,
                    boldAdvance,
                )
            }
        cache.put(codePoint, glyphs)
        return glyphs
    }

    private fun canonical(font: Font): Font =
        fonts.firstOrNull { it == font } ?: font.also { fonts.add(it) }

    companion object {
        /** Cells whose glyphs cannot be drawn this way (no glyphs, or font variation overrides). */
        val UNRUNNABLE =
            CellGlyphs(
                IntArray(0),
                FloatArray(0),
                emptyArray(),
                Float.POSITIVE_INFINITY,
                Float.POSITIVE_INFINITY,
            )
        const val MAX_CACHED = 4096
    }
}

/**
 * A row's box-drawing cells, drawn as upstream's per-cell pass draws them (drawLine): termlib's box
 * renderer, joining the dashes of horizontal neighbours and of vertical ones above and below.
 */
internal class BoxCells(
    private val cells: PackedCells,
    private val row: Int,
    private val charWidth: Float,
    private val charHeight: Float,
    private val paint: TextPaint,
    private val above: TerminalLine?,
    private val below: TerminalLine?,
) {
    private val renderer = (paint as? TerminalTextPaint)?.boxDrawing ?: TerminalBoxDrawing()

    fun character(col: Int): Char? = cells.boxCharacter(col)

    /** Geometry exactly as drawLine computes it, so seams round alike: x and right from columns. */
    fun draw(canvas: Canvas, box: Char, col: Int, width: Int, fg: Int) {
        val dashes = boxNeighbourDashes(cells, col, above, below)
        renderer.draw(
            canvas,
            box,
            col * charWidth,
            row * charHeight,
            charWidth * width,
            charHeight,
            fg,
            paint.textSize,
            dashes,
            right = (col + width) * charWidth,
            bottom = (row + 1) * charHeight,
        )
    }
}

/** Run buffers, used only during one row's draw on the main thread. */
@RequiresApi(31)
private object RowRuns {
    private val perPaint = WeakHashMap<TextPaint, PaintGlyphs>()

    private var ids = IntArray(64)
    private var positions = FloatArray(128)
    private var count = 0
    private var batchFont: Font? = null
    private var runColor = 0
    private var runStyle = -1

    fun draw(
        canvas: Canvas,
        cells: PackedCells,
        baseline: Float,
        charWidth: Float,
        paint: TextPaint,
        boxes: BoxCells?,
    ) {
        // A previous row that threw part-way leaves nothing behind.
        count = 0
        batchFont = null
        runStyle = -1
        paint.isUnderlineText = false
        paint.isStrikeThruText = false
        val shaping = glyphsFor(paint)
        for (col in 0 until cells.size) {
            val width = cells.width(col)
            if (width == 0 || cells.blank(col) || cells.placeholder(col)) continue
            val flags = cells.flags(col)
            val fg =
                (if (flags and 32 != 0) cells.background(col) else cells.foreground(col)).toArgb()
            val style = flags and 9
            val x = col * charWidth
            val cellWidth = charWidth * width
            val box = boxes?.character(col)
            if (box != null) {
                // Ends the run, in order, like any cell drawn its own way.
                flush(canvas, shaping)
                boxes.draw(canvas, box, col, width, fg)
                continue
            }
            val glyphs = shaping.glyphs(cells.singleCodePoint(col))
            val advance = if (style and 1 != 0) glyphs.boldAdvance else glyphs.advance
            if (glyphs === PaintGlyphs.UNRUNNABLE || advance > cellWidth * (1 + FIT_TOLERANCE)) {
                // Combining marks, squeezed glyphs and the like keep the per-cell path, in order.
                flush(canvas, shaping)
                apply(paint, fg, style)
                cells.draw(canvas, col, x, baseline, paint, cellWidth)
                continue
            }
            if (fg != runColor || style != runStyle) {
                flush(canvas, shaping)
                runColor = fg
                runStyle = style
            }
            for (i in glyphs.ids.indices) {
                if (glyphs.fonts[i] !== batchFont) {
                    drawBatch(canvas, shaping)
                    batchFont = glyphs.fonts[i]
                }
                append(
                    glyphs.ids[i],
                    x + glyphs.positions[i * 2],
                    baseline + glyphs.positions[i * 2 + 1],
                )
            }
        }
        flush(canvas, shaping)
    }

    private fun glyphsFor(paint: TextPaint): PaintGlyphs {
        val config = GlyphConfig.of(paint)
        perPaint[paint]?.let { if (it.config == config && !it.full) return it }
        return PaintGlyphs(paint, config).also { perPaint[paint] = it }
    }

    private fun apply(paint: TextPaint, color: Int, style: Int) {
        paint.color = color
        paint.isFakeBoldText = style and 1 != 0
        paint.textSkewX = if (style and 8 != 0) -0.25f else 0f
    }

    /** Ends the current run: its glyphs draw with its color and style. */
    private fun flush(canvas: Canvas, shaping: PaintGlyphs) {
        drawBatch(canvas, shaping)
        runStyle = -1
    }

    private fun drawBatch(canvas: Canvas, shaping: PaintGlyphs) {
        val font = batchFont
        if (count > 0 && font != null) {
            apply(shaping.glyphPaint, runColor, runStyle)
            canvas.drawGlyphs(ids, 0, positions, 0, count, font, shaping.glyphPaint)
        }
        count = 0
        batchFont = null
    }

    private fun append(id: Int, x: Float, y: Float) {
        if (count == ids.size) {
            ids = ids.copyOf(count * 2)
            positions = positions.copyOf(count * 4)
        }
        ids[count] = id
        positions[count * 2] = x
        positions[count * 2 + 1] = y
        count++
    }
}
