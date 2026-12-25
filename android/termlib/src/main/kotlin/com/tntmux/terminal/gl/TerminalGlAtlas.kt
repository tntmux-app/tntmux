package com.tntmux.terminal.gl

import androidx.collection.MutableIntObjectMap
import androidx.collection.MutableLongObjectMap
import androidx.collection.MutableLongSet
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.round
import kotlin.math.roundToInt
import org.connectbot.terminal.PackedCells
import org.connectbot.terminal.ShapedLine

/**
 * The cell metrics that a tile's glyphs draw at, in layout pixels. [scale] is the device pixels per
 * layout pixel that glyphs are rasterized at. [linear] is whether text is laid out linearly, as it
 * is at a fixed size.
 */
internal data class TerminalGlMetrics(
    val fontPixels: Float,
    val cellWidth: Float,
    val cellHeight: Float,
    val baseline: Float,
    val scale: Float,
    val linear: Boolean = true,
)

/**
 * A rasterised glyph: premultiplied ARGB [pixels] cropped to its ink, with the cell's top-left
 * corner at ([originX], [originY]) in them. [color] glyphs (emoji) keep their own colors; others
 * are white coverage, tinted by their cell's color.
 */
internal class TerminalGlRaster(
    val width: Int,
    val height: Int,
    val pixels: IntArray,
    val originX: Int,
    val originY: Int,
    val color: Boolean,
    /** For text, the row its baseline was rounded to (as Skia rounds it), counted from its top. */
    val baseline: Int = 0,
)

/** Draws one cell's glyph as the Canvas renderer would, or null when it has no ink. */
internal fun interface TerminalGlRasterizer {
    /**
     * [phase] quarters of a pixel right of the cell's whole pixel (linear text falls between pixels
     * so, as in Skia).
     */
    fun rasterize(
        cells: PackedCells,
        col: Int,
        metrics: TerminalGlMetrics,
        phase: Int,
    ): TerminalGlRaster?

    /**
     * A cell's decorations ([TerminalGlDecoration]) across exactly its [columns], as the Canvas
     * renderer draws them, cell-exact; null when there are none.
     */
    fun decoration(kind: Int, columns: Int, metrics: TerminalGlMetrics): TerminalGlRaster? = null

    /**
     * Box-drawing or block character [ch] across its [columns], [width] by [height] device pixels,
     * as [TerminalBoxDrawing] draws it there joining the neighbours' [dashes]
     * ([boxNeighbourDashes]), with its dashes and shading aligned as for a cell at ([left], [top]);
     * null when it has no ink.
     */
    fun box(
        ch: Char,
        columns: Int,
        dashes: Int,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        metrics: TerminalGlMetrics,
    ): TerminalGlRaster? = null

    /**
     * [col]'s cluster in shaped row [line] as the Canvas pass draws it ([ShapedLine.drawCell]), its
     * visual cell's corner at the raster's origin; [PLAIN] where drawCell draws nothing and the
     * pass draws the cell plainly; null when it has no ink.
     */
    fun shaped(
        line: ShapedLine,
        cells: PackedCells,
        col: Int,
        metrics: TerminalGlMetrics,
    ): TerminalGlRaster? = PLAIN

    companion object {
        /** A shaped row's cell the Canvas pass draws plainly ([shaped]). */
        val PLAIN = TerminalGlRaster(0, 0, IntArray(0), 0, 0, false)
    }
}

/**
 * What a box cell's drawing ([TerminalBoxDrawing]) depends on besides its character and size: the
 * neighbours' dashes its arms take, and where its dashes and shading fall, which repeat every
 * [periodX] pixels across and [periodY] down from the terminal's corner.
 */
internal object TerminalGlBoxPattern {
    /**
     * The neighbours' [dashes] that can change [ch]: those on its arms; none for its own dashes,
     * blocks and diagonals; all for a round corner, an arc only while no neighbour dashes at all.
     */
    fun dashes(ch: Char, dashes: Int): Int =
        when {
            ch.code >= 0x2580 ||
                ch.code in 0x2571..0x2573 ||
                boxDashKind(ch.code, true) != 0 ||
                boxDashKind(ch.code, false) != 0 -> 0
            ch.code in 0x256D..0x2570 -> dashes
            else -> onArms(ch, dashes)
        }

    /**
     * How often [ch]'s pattern repeats across a cell [width] pixels wide, joining [dashes]; 1 for
     * none.
     */
    fun periodX(ch: Char, dashes: Int, width: Float): Int =
        period(
            ch,
            boxDashKind(ch.code, true),
            boxDashKind(ch.code, false),
            onArms(ch, dashes),
            width,
        )

    /**
     * How often [ch]'s pattern repeats down, as [periodX]; a cell with one sits at a row's own
     * phase.
     */
    fun periodY(ch: Char, dashes: Int, width: Float): Int =
        period(
            ch,
            boxDashKind(ch.code, false),
            boxDashKind(ch.code, true),
            onArms(ch, dashes) ushr 4,
            width,
        )

    private fun period(ch: Char, along: Int, across: Int, dashes: Int, width: Float): Int =
        when {
            // Shading's dots are a tile of width / 12 pixels, every other tile.
            ch.code in 0x2591..0x2593 -> 2 * max(1f, floor(width / 12f)).toInt()
            along != 0 -> dash(along, width)
            across != 0 -> 1
            else -> lcm(dash(dashes and 3, width), dash((dashes ushr 2) and 3, width))
        }

    /** [dashes] on the arms [ch] has: only those draw dashed. */
    private fun onArms(ch: Char, dashes: Int): Int {
        val arms = if (ch.code in 0x2500..0x257F) Character.digit(ARMS[ch.code - 0x2500], 16) else 0
        var mask = 0
        for (arm in 0..3) if (arms and (1 shl arm) != 0) mask = mask or (3 shl (arm * 2))
        return dashes and mask
    }

    /** TerminalBoxDrawing's dash period for [style] (0 for none: period 1). */
    private fun dash(style: Int, width: Float): Int =
        if (style == 0) 1 else max(2, round(width / (style + 1)).toInt())

    private fun lcm(a: Int, b: Int): Int {
        var x = a
        var y = b
        while (y != 0) x = y.also { y = x % y }
        return a / x * b
    }

    /**
     * The arms of U+2500 to U+257F, a hex digit each (left 1, right 2, up 4, down 8), as
     * TerminalBoxDrawing's connections table has them.
     */
    private const val ARMS =
        "33cc33cc33ccaaaa999966665555eeeeeeeeddddddddbbbbbbbb77777777ffffffffffffffff" +
            "33cc3caaa999666555eeedddbbb777fffa956000142814283c3c"
}

/**
 * A cell's decorations as bits: its underline style (single, double, curly), strikethrough, and
 * link.
 */
internal object TerminalGlDecoration {
    const val SINGLE = 1
    const val DOUBLE = 2
    const val CURLY = 3
    const val UNDERLINE_MASK = 3
    const val STRIKE = 4
    const val LINK = 8

    /**
     * The decorations of a cell with [flags] (underline style in bits 1-2, strikethrough 128), and
     * a [link].
     */
    fun of(flags: Int, link: Boolean): Int =
        ((flags ushr 1) and UNDERLINE_MASK) or
            (if (flags and 128 != 0) STRIKE else 0) or
            (if (link) LINK else 0)
}

/**
 * A glyph in the atlas: its texels, and where they sit relative to the cell's top-left corner, in
 * device pixels.
 */
internal class TerminalGlGlyph(
    val u: Int,
    val v: Int,
    val width: Int,
    val height: Int,
    val offsetX: Int,
    val offsetY: Int,
    val color: Boolean,
    /** For text, how many of its rows lie above its baseline's ([TerminalGlRaster.baseline]). */
    val baseline: Int = 0,
)

/**
 * The glyph atlas's CPU side (docs/rendering.md, "The GL desktop"): which glyphs a square [size]
 * texture holds and where. Glyphs pack onto shelves, a texel apart; the GL thread uploads [pending]
 * rasters before drawing.
 *
 * A glyph that no longer fits clears the atlas and starts a new [generation], so tiles build their
 * instances again. That happens at most once a frame ([beginFrame]): after it, a glyph that doesn't
 * fit is left out of the frame, so glyphs one frame can't hold never clear the atlas over and over.
 * Glyphs are keyed by text, style, width and size alone, which holds while every tile draws one
 * typeface whose cell follows from its size.
 */
internal class TerminalGlAtlas(
    private val size: Int,
    private val rasterizer: TerminalGlRasterizer,
) {
    class Upload(val x: Int, val y: Int, val raster: TerminalGlRaster)

    var generation = 0
        private set

    val pending = ArrayList<Upload>()

    /**
     * How far the furthest glyph's ink reaches above or below its cell, in device pixels: what a
     * changed row's damage must widen by.
     */
    var verticalOverflow = 0
        private set

    // A single code point looks up by a packed key; anything else (combining marks, sequences) by
    // text.
    private val glyphs = MutableLongObjectMap<TerminalGlGlyph>()
    private val textGlyphs = HashMap<String, TerminalGlGlyph>()
    // Glyphs over exactly their cells (decorations) depend on all the cell's metrics, so they key
    // by those first.
    private val cellGlyphs = HashMap<TerminalGlMetrics, CellGlyphs>()
    private var lastCellGlyphs: CellGlyphs? = null

    // Glyphs with no room this frame, so their other cells don't rasterise them again.
    private val noRoom = MutableLongSet()
    private val noRoomText = HashSet<String>()
    private var shelfX = 0
    private var shelfY = 0
    private var shelfHeight = 0
    private var clearedThisFrame = false

    /** Starts a frame: until the next, the atlas may clear itself once. */
    fun beginFrame() {
        clearedThisFrame = false
        noRoom.clear()
        noRoomText.clear()
        cellGlyphs.values.forEach { it.noRoom.clear() }
    }

    /**
     * Drops every glyph and starts a new [generation], as when the GL surface has gone with its
     * texture.
     */
    fun reset() {
        glyphs.clear()
        textGlyphs.clear()
        cellGlyphs.clear()
        lastCellGlyphs = null
        noRoom.clear()
        noRoomText.clear()
        pending.clear()
        shelfX = 0
        shelfY = 0
        shelfHeight = 0
        verticalOverflow = 0
        generation++
    }

    /**
     * [col]'s glyph in [cells] at [metrics], rasterised the first time it is asked for; null when
     * it has no ink, or no room this frame.
     */
    fun glyph(
        cells: PackedCells,
        col: Int,
        metrics: TerminalGlMetrics,
        phase: Int = 0,
    ): TerminalGlGlyph? {
        val flags = cells.flags(col)
        val bold = flags and BOLD != 0
        val italic = flags and ITALIC != 0
        val width = cells.width(col)
        val size = (metrics.fontPixels * metrics.scale * SIZE_STEPS).roundToInt().toLong()
        val codePoint = cells.singleCodePoint(col)
        if (codePoint >= 0) {
            val key =
                codePoint.toLong() or
                    (if (bold) 1L shl 21 else 0L) or
                    (if (italic) 1L shl 22 else 0L) or
                    (width.toLong() shl 23) or
                    (if (metrics.linear) 1L shl 26 else 0L) or
                    (phase.toLong() shl 27) or
                    (size shl 32)
            if (key in noRoom) return null
            var glyph = glyphs[key]
            if (glyph == null) {
                glyph = add(cells, col, metrics, phase)
                if (glyph == null) {
                    noRoom += key
                    return null
                }
                glyphs[key] = glyph
            }
            return glyph.takeIf { it !== NONE }
        }
        val key = "${cells.text(col, col + 1)}|$bold|$italic|$width|$size|${metrics.linear}|$phase"
        if (key in noRoomText) return null
        var glyph = textGlyphs[key]
        if (glyph == null) {
            glyph = add(cells, col, metrics, phase)
            if (glyph == null) {
                noRoomText += key
                return null
            }
            textGlyphs[key] = glyph
        }
        return glyph.takeIf { it !== NONE }
    }

    /**
     * A cell's [kind] of decorations ([TerminalGlDecoration]) across [columns] at [metrics]; null
     * for none or no room.
     */
    fun decoration(kind: Int, columns: Int, metrics: TerminalGlMetrics): TerminalGlGlyph? =
        if (kind == 0) null
        else
            cellGlyph(metrics, kind.toLong() or (columns.toLong() shl 4)) {
                rasterizer.decoration(kind, columns, metrics)
            }

    /**
     * The glyph [key] among those over exactly their cells at [metrics], rasterised the first time;
     * null for no ink or no room.
     */
    private inline fun cellGlyph(
        metrics: TerminalGlMetrics,
        key: Long,
        rasterize: () -> TerminalGlRaster?,
    ): TerminalGlGlyph? {
        val held = cellGlyphs(metrics)
        if (key in held.noRoom) return null
        var glyph = held.glyphs[key]
        if (glyph == null) {
            val raster = rasterize()
            glyph = if (raster == null) NONE else place(raster, metrics)
            if (glyph == null) {
                held.noRoom += key
                return null
            }
            // Placing it may have cleared the atlas, and with it the glyphs held at these metrics.
            cellGlyphs(metrics).glyphs[key] = glyph
        }
        return glyph.takeIf { it !== NONE }
    }

    private fun cellGlyphs(metrics: TerminalGlMetrics): CellGlyphs =
        (lastCellGlyphs?.takeIf { it.metrics == metrics }
                ?: cellGlyphs.getOrPut(metrics) { CellGlyphs(metrics) })
            .also { lastCellGlyphs = it }

    /**
     * Box-drawing or block character [ch] across [columns] at [metrics], [width] by [height] device
     * pixels (its cell's whole pixels, [TerminalGlSnap.span], a pixel either side of the cell's
     * size), joining [dashes] ([boxNeighbourDashes]), its patterns aligned as at ([left], [top])
     * device pixels from the terminal's corner; null for no ink or no room. Cells whose patterns
     * fall alike share one.
     */
    fun box(
        ch: Char,
        columns: Int,
        dashes: Int,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        metrics: TerminalGlMetrics,
    ): TerminalGlGlyph? {
        val joined = TerminalGlBoxPattern.dashes(ch, dashes)
        val cellWidth = metrics.cellWidth * metrics.scale * columns
        val x = phase(left, TerminalGlBoxPattern.periodX(ch, joined, cellWidth))
        val y = phase(top, TerminalGlBoxPattern.periodY(ch, joined, cellWidth))
        // The size apart from the cell's own, rounded down: 0 or 1 a side (2 bits each, to be
        // sure).
        val wider = (width - floor(cellWidth).toInt()).toLong() and 3
        val taller = (height - floor(metrics.cellHeight * metrics.scale).toInt()).toLong() and 3
        val key =
            BOX or
                (ch.code - 0x2500).toLong() or
                ((columns - 1).toLong() shl 8) or
                (joined.toLong() shl 10) or
                (x.toLong() shl 18) or
                (y.toLong() shl 34) or
                (wider shl 50) or
                (taller shl 52)
        return cellGlyph(metrics, key) {
            rasterizer.box(ch, columns, joined, x, y, width, height, metrics)
        }
    }

    /**
     * Where in its pattern of [period] pixels a cell at [position] falls (16 bits; positions beyond
     * are their own).
     */
    private fun phase(position: Int, period: Int): Int =
        if (period <= 1) 0 else Math.floorMod(position, minOf(period, 1 shl 16))

    /**
     * [col]'s cluster in shaped row [line] at [metrics] ([TerminalGlRasterizer.shaped]), rasterised
     * the first time; [PLAIN] for a cell the row draws plainly; null for no ink or no room.
     * Clusters are held per layout, which the shaping engine keeps while its rows show.
     */
    fun shaped(
        line: ShapedLine,
        cells: PackedCells,
        col: Int,
        metrics: TerminalGlMetrics,
    ): TerminalGlGlyph? {
        val key = col * 16 + (cells.flags(col) and (BOLD or ITALIC))
        cellGlyphs(metrics).shaped[line]?.get(key)?.let {
            return it.takeIf { glyph -> glyph !== NONE }
        }
        val raster = rasterizer.shaped(line, cells, col, metrics)
        val glyph =
            when {
                raster === TerminalGlRasterizer.PLAIN -> PLAIN
                raster == null -> NONE
                else -> place(raster, metrics) ?: return null
            }
        // Placing it may have cleared the atlas, and with it the glyphs held at these metrics.
        cellGlyphs(metrics).shaped.getOrPut(line) { MutableIntObjectMap() }[key] = glyph
        return glyph.takeIf { it !== NONE }
    }

    /**
     * The glyph placed in the atlas, [NONE] when it has no ink or can never fit, null when this
     * frame has no room.
     */
    private fun add(
        cells: PackedCells,
        col: Int,
        metrics: TerminalGlMetrics,
        phase: Int,
    ): TerminalGlGlyph? {
        val raster = rasterizer.rasterize(cells, col, metrics, phase) ?: return NONE
        return place(raster, metrics)
    }

    /**
     * [raster] placed in the atlas, [NONE] when it can never fit, null when this frame has no room.
     */
    private fun place(raster: TerminalGlRaster, metrics: TerminalGlMetrics): TerminalGlGlyph? {
        if (raster.width + GUTTER > size || raster.height + GUTTER > size) return NONE
        if (!fits(raster)) {
            if (clearedThisFrame) return null
            reset()
            clearedThisFrame = true
        }
        if (shelfX + raster.width + GUTTER > size) {
            shelfX = 0
            shelfY += shelfHeight
            shelfHeight = 0
        }
        pending += Upload(shelfX, shelfY, raster)
        val glyph =
            TerminalGlGlyph(
                shelfX,
                shelfY,
                raster.width,
                raster.height,
                -raster.originX,
                -raster.originY,
                raster.color,
                raster.baseline,
            )
        shelfX += raster.width + GUTTER
        shelfHeight = maxOf(shelfHeight, raster.height + GUTTER)
        // The cell's height rounded down, so ink below it errs on the large side.
        val cellHeight = floor(metrics.cellHeight * metrics.scale).toInt()
        verticalOverflow =
            maxOf(verticalOverflow, raster.originY, raster.height - raster.originY - cellHeight)
        return glyph
    }

    private fun fits(raster: TerminalGlRaster): Boolean {
        val y = if (shelfX + raster.width + GUTTER > size) shelfY + shelfHeight else shelfY
        return y + raster.height + GUTTER <= size
    }

    /** Glyphs over exactly their cells at one cell's [metrics]. */
    private class CellGlyphs(val metrics: TerminalGlMetrics) {
        val glyphs = MutableLongObjectMap<TerminalGlGlyph>()
        val noRoom = MutableLongSet()

        /**
         * Shaped rows' clusters, by layout and then column and style; a layout no row shows any
         * more goes.
         */
        val shaped = java.util.WeakHashMap<ShapedLine, MutableIntObjectMap<TerminalGlGlyph>>()
    }

    internal companion object {
        private const val BOLD = 1
        private const val ITALIC = 8
        private const val GUTTER = 1

        /** Box glyphs' keys, apart from decorations' among the glyphs over exactly their cells. */
        private const val BOX = 1L shl 62

        /** Glyph sizes are told apart to a quarter pixel. */
        private const val SIZE_STEPS = 4f

        private val NONE = TerminalGlGlyph(0, 0, 0, 0, 0, 0, false)

        /**
         * A shaped row's cell drawn plainly, as the Canvas pass draws it when drawCell declines
         * ([shaped]).
         */
        val PLAIN = TerminalGlGlyph(0, 0, 0, 0, 0, 0, false)
    }
}
