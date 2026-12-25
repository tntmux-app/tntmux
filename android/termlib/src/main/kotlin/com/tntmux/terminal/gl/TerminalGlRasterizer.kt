package com.tntmux.terminal.gl

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.os.Build
import kotlin.math.ceil
import kotlin.math.floor
import org.connectbot.terminal.PackedCells
import org.connectbot.terminal.ShapedLine
import org.connectbot.terminal.TerminalTextPaint

/**
 * Rasterises a cell's glyph for the GL atlas exactly as the Canvas renderer draws it (drawLine's
 * per-cell pass): the same [TerminalTextPaint], fake bold and italic skew and fallback-glyph
 * fitting, in white so the GPU tints it, with linear sub-pixel text where the metrics are
 * [TerminalGlMetrics.linear]. The cell's top-left corner sits [padding] pixels in, so overhanging
 * ink fits. Box-drawing and block characters ([box]) are cell-exact; decorations ([decoration])
 * span their cell.
 */
internal class TerminalGlPaintRasterizer(private val typeface: Typeface) : TerminalGlRasterizer {
    private var paint: TerminalTextPaint? = null
    private var bitmap: Bitmap? = null
    private var canvas: Canvas? = null
    private var pixels = IntArray(0)
    private var layoutPaint: TerminalTextPaint? = null
    private val strokes =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
            color = Color.WHITE
        }
    private val curl = Path()
    private val stretch = Matrix()

    override fun rasterize(
        cells: PackedCells,
        col: Int,
        metrics: TerminalGlMetrics,
        phase: Int,
    ): TerminalGlRaster? {
        val textSize = metrics.fontPixels * metrics.scale
        val paint = paint(textSize, metrics.linear)
        val flags = cells.flags(col)
        paint.color = Color.WHITE
        paint.isFakeBoldText = flags and 1 != 0
        paint.textSkewX = if (flags and 8 != 0) -0.25f else 0f
        val pad = padding(textSize)
        val cellWidth = metrics.cellWidth * metrics.scale * cells.width(col)
        val cellHeight = metrics.cellHeight * metrics.scale
        val width = ceil(cellWidth).toInt() + pad * 2
        val height = ceil(cellHeight).toInt() + pad * 2
        val canvas = canvas(width, height)
        val baseline = pad + metrics.baseline * metrics.scale
        cells.draw(canvas, col, pad + phase / 4f, baseline, paint, cellWidth)
        return crop(width, height, pad, skiaRound(baseline))
    }

    /**
     * [col]'s cluster in shaped row [line] as the Canvas pass draws it ([ShapedLine.drawCell] with
     * the layout-size paint, scaled), its visual cell's corner [padding] pixels in;
     * [TerminalGlRasterizer.PLAIN] where drawCell draws nothing (the pass then draws the cell
     * plainly), and below API 31, where nothing is shaped.
     */
    override fun shaped(
        line: ShapedLine,
        cells: PackedCells,
        col: Int,
        metrics: TerminalGlMetrics,
    ): TerminalGlRaster? {
        if (Build.VERSION.SDK_INT < 31) return TerminalGlRasterizer.PLAIN
        val flags = cells.flags(col)
        val paint = layoutPaint(metrics.fontPixels, metrics.linear)
        paint.color = Color.WHITE
        paint.isFakeBoldText = flags and 1 != 0
        paint.textSkewX = if (flags and 8 != 0) -0.25f else 0f
        val pad = padding(metrics.fontPixels * metrics.scale)
        val columns = cells.width(col)
        // The cell sits where it falls between pixels, drawCell's clip with it, as in the Canvas
        // pass: the
        // GPU puts the raster's origin on the cell's left edge rounded to a pixel
        // (TerminalGlSnap.edge).
        val left = line.visualColumn(col) * metrics.cellWidth
        val offset = left * metrics.scale - TerminalGlSnap.edge(0f, left, metrics.scale)
        val width = ceil(metrics.cellWidth * metrics.scale * columns).toInt() + 1 + pad * 2
        val height = ceil(metrics.cellHeight * metrics.scale).toInt() + pad * 2
        val canvas = canvas(width, height)
        canvas.save()
        canvas.translate(pad + offset, pad.toFloat())
        canvas.scale(metrics.scale, metrics.scale)
        canvas.translate(-left, 0f)
        line.prepareDraw(canvas)
        val drawn = line.drawCell(canvas, col, metrics.baseline, paint, metrics.cellWidth, columns)
        canvas.restore()
        // The layout paint also measures the strikethrough: leave it plain.
        paint.isFakeBoldText = false
        paint.textSkewX = 0f
        return if (drawn)
            crop(width, height, pad, skiaRound(pad + metrics.baseline * metrics.scale))
        else TerminalGlRasterizer.PLAIN
    }

    /**
     * The box cell on [width] by [height] whole pixels, as [TerminalBoxDrawing] draws it there
     * (docs/rendering.md, "Row heights").
     */
    override fun box(
        ch: Char,
        columns: Int,
        dashes: Int,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        metrics: TerminalGlMetrics,
    ): TerminalGlRaster? {
        if (width <= 0 || height <= 0) return null
        val textSize = metrics.fontPixels * metrics.scale
        val cellWidth = metrics.cellWidth * metrics.scale * columns
        val cellHeight = metrics.cellHeight * metrics.scale
        val canvas = canvas(width, height)
        canvas.save()
        canvas.translate(-left.toFloat(), -top.toFloat())
        paint(textSize, metrics.linear)
            .boxDrawing
            .draw(
                canvas,
                ch,
                left.toFloat(),
                top.toFloat(),
                cellWidth,
                cellHeight,
                Color.WHITE,
                textSize,
                dashes,
                right = (left + width).toFloat(),
                bottom = (top + height).toFloat(),
            )
        canvas.restore()
        return exact(width, height)
    }

    /**
     * The canvas's [width] by [height] corner, premultiplied, the cell's top-left at its own; null
     * with no ink.
     */
    private fun exact(width: Int, height: Int): TerminalGlRaster? {
        if (pixels.size < width * height) pixels = IntArray(width * height)
        bitmap!!.getPixels(pixels, 0, width, 0, 0, width, height)
        val ink = IntArray(width * height)
        var any = false
        for (i in ink.indices) {
            val p = pixels[i]
            val alpha = p ushr 24
            if (alpha != 0) any = true
            ink[i] =
                (alpha shl 24) or
                    (premultiply((p ushr 16) and 0xFF, alpha) shl 16) or
                    (premultiply((p ushr 8) and 0xFF, alpha) shl 8) or
                    premultiply(p and 0xFF, alpha)
        }
        return if (any) TerminalGlRaster(width, height, ink, 0, 0, color = false) else null
    }

    /**
     * Underlines (single, double, curly), strikethrough and a link's underline as drawLine draws
     * them (a 1-pixel anti-aliased stroke), across the cell's whole pixels rounded down, the layout
     * cell stretched onto them, so neighbouring cells' lines join without a seam once the GPU
     * stretches them over exactly the cell; down, a pixel a pixel, cropped to the lines, which may
     * overhang it.
     */
    override fun decoration(
        kind: Int,
        columns: Int,
        metrics: TerminalGlMetrics,
    ): TerminalGlRaster? {
        if (kind == 0) return null
        val cellWidth = metrics.cellWidth * columns
        val width = floor(cellWidth * metrics.scale).toInt().coerceAtLeast(1)
        // Down to where the lowest stroke can reach: curly and double underlines may overhang the
        // cell.
        val height =
            ceil(maxOf(metrics.cellHeight, metrics.baseline + DECORATION_DEPTH) * metrics.scale)
                .toInt()
        val canvas = canvas(width, height)
        // Device pixels, the stroke too; only the curly line's points stretch across (a uniform
        // stroke
        // covers its pixels as the Canvas pass's does).
        val scale = metrics.scale
        strokes.strokeWidth = scale
        fun line(y: Float) = canvas.drawLine(0f, y * scale, width.toFloat(), y * scale, strokes)
        val baseline = metrics.baseline
        val underline = kind and TerminalGlDecoration.UNDERLINE_MASK
        if (underline == TerminalGlDecoration.SINGLE || kind and TerminalGlDecoration.LINK != 0)
            line(baseline + 2f)
        if (kind and TerminalGlDecoration.STRIKE != 0)
            line(
                baseline +
                    layoutPaint(metrics.fontPixels, metrics.linear).fontMetrics.ascent * 0.35f,
            )
        if (underline == TerminalGlDecoration.DOUBLE) {
            line(baseline + 2f)
            line(baseline + 2f + DOUBLE_SPACING)
        }
        if (underline == TerminalGlDecoration.CURLY) {
            val curve = curly(cellWidth, baseline, metrics.cellWidth)
            curve.transform(stretch.apply { setScale(width / cellWidth, scale) })
            canvas.drawPath(curve, strokes)
        }
        return rows(width, height)
    }

    /**
     * The canvas's [width] by [height] corner cropped to its inked rows, premultiplied, the cell's
     * top at row -originY.
     */
    private fun rows(width: Int, height: Int): TerminalGlRaster? {
        if (pixels.size < width * height) pixels = IntArray(width * height)
        bitmap!!.getPixels(pixels, 0, width, 0, 0, width, height)
        var top = height
        var bottom = -1
        for (y in 0 until height) for (x in 0 until width) {
            if (pixels[y * width + x] ushr 24 == 0) continue
            top = minOf(top, y)
            bottom = y
        }
        if (bottom < 0) return null
        val ink = IntArray(width * (bottom - top + 1))
        for (i in ink.indices) {
            val p = pixels[top * width + i]
            val alpha = p ushr 24
            ink[i] =
                (alpha shl 24) or
                    (premultiply((p ushr 16) and 0xFF, alpha) shl 16) or
                    (premultiply((p ushr 8) and 0xFF, alpha) shl 8) or
                    premultiply(p and 0xFF, alpha)
        }
        return TerminalGlRaster(width, bottom - top + 1, ink, 0, -top, color = false)
    }

    /**
     * drawLine's curly underline: a zigzag of two waves a cell, from the top of a wave, 3 pixels
     * below the [baseline].
     */
    private fun curly(width: Float, baseline: Float, cellWidth: Float): Path {
        curl.reset()
        val halfWave = cellWidth / CURLY_CYCLES_PER_CELL / 2
        val middle = baseline + 3f
        curl.moveTo(0f, middle - CURLY_AMPLITUDE)
        var x = 0f
        var down = true
        while (x < width) {
            x = minOf(x + halfWave, width)
            curl.lineTo(x, if (down) middle + CURLY_AMPLITUDE else middle - CURLY_AMPLITUDE)
            down = !down
        }
        return curl
    }

    /** The text paint at the cell's own (layout) size, for the strikethrough's height. */
    private fun layoutPaint(fontPixels: Float, linear: Boolean): TerminalTextPaint {
        layoutPaint
            ?.takeIf { it.textSize == fontPixels && it.isLinearText == linear }
            ?.let {
                return it
            }
        return TerminalTextPaint(typeface, fontPixels)
            .apply {
                if (linear) {
                    isLinearText = true
                    isSubpixelText = true
                }
            }
            .also { layoutPaint = it }
    }

    private fun paint(textSize: Float, linear: Boolean): TerminalTextPaint {
        paint
            ?.takeIf { it.textSize == textSize && it.isLinearText == linear }
            ?.let {
                return it
            }
        return TerminalTextPaint(typeface, textSize)
            .apply {
                if (linear) {
                    isLinearText = true
                    isSubpixelText = true
                }
            }
            .also { paint = it }
    }

    /** A canvas at least [width] by [height], cleared there. */
    private fun canvas(width: Int, height: Int): Canvas {
        val current = bitmap
        if (current == null || current.width < width || current.height < height) {
            current?.recycle()
            bitmap =
                Bitmap.createBitmap(
                    maxOf(width, current?.width ?: 0),
                    maxOf(height, current?.height ?: 0),
                    Bitmap.Config.ARGB_8888,
                )
            canvas = Canvas(bitmap!!)
        }
        val canvas = canvas!!
        canvas.save()
        canvas.clipRect(0, 0, width, height)
        canvas.drawColor(0, PorterDuff.Mode.CLEAR)
        canvas.restore()
        return canvas
    }

    /**
     * The drawn ink, premultiplied and cropped, with the cell's corner at [pad] in the canvas; null
     * with no ink.
     */
    /** The pixel row Skia puts a baseline at [y] on. */
    private fun skiaRound(y: Float): Int = floor(y + 0.5f).toInt()

    /**
     * The canvas's ink, the cell's corner [pad] pixels in and its baseline on row [baseline]; null
     * with none.
     */
    private fun crop(width: Int, height: Int, pad: Int, baseline: Int): TerminalGlRaster? {
        if (pixels.size < width * height) pixels = IntArray(width * height)
        bitmap!!.getPixels(pixels, 0, width, 0, 0, width, height)
        var left = width
        var top = height
        var right = -1
        var bottom = -1
        var color = false
        for (y in 0 until height) for (x in 0 until width) {
            val p = pixels[y * width + x]
            val alpha = p ushr 24
            if (alpha == 0) continue
            if (x < left) left = x
            if (x > right) right = x
            if (y < top) top = y
            if (y > bottom) bottom = y
            // getPixels unpremultiplies: white text stays white wherever it has coverage, emoji
            // don't.
            if (
                alpha > 16 &&
                    ((p ushr 16) and 0xFF < 240 || (p ushr 8) and 0xFF < 240 || p and 0xFF < 240)
            )
                color = true
        }
        if (right < 0) return null
        val inkWidth = right - left + 1
        val inkHeight = bottom - top + 1
        val ink = IntArray(inkWidth * inkHeight)
        for (y in 0 until inkHeight) for (x in 0 until inkWidth) {
            val p = pixels[(top + y) * width + left + x]
            val alpha = p ushr 24
            ink[y * inkWidth + x] =
                (alpha shl 24) or
                    (premultiply((p ushr 16) and 0xFF, alpha) shl 16) or
                    (premultiply((p ushr 8) and 0xFF, alpha) shl 8) or
                    premultiply(p and 0xFF, alpha)
        }
        return TerminalGlRaster(
            inkWidth,
            inkHeight,
            ink,
            pad - left,
            pad - top,
            color,
            baseline - top,
        )
    }

    private fun premultiply(channel: Int, alpha: Int) = (channel * alpha + 127) / 255

    companion object {
        /**
         * Room around a cell for ink that overhangs it: a third of the text size, which italic and
         * fallback glyphs need.
         */
        fun padding(textSize: Float) = ceil(textSize / 3f).toInt()

        // drawLine's decoration geometry (Terminal.kt): layout pixels.
        private const val DOUBLE_SPACING = 2f

        /**
         * How far below the baseline a decoration's ink can reach: the curly line's troughs (3 +
         * 1.5 down) with its stroke and edge.
         */
        private const val DECORATION_DEPTH = 6f
        private const val CURLY_CYCLES_PER_CELL = 2f
        private const val CURLY_AMPLITUDE = 1.5f
    }
}
