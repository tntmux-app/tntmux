package com.tntmux.terminal.gl

import androidx.compose.ui.graphics.toArgb
import java.util.BitSet
import java.util.IdentityHashMap
import kotlin.math.floor
import org.connectbot.terminal.CellData
import org.connectbot.terminal.CursorShape
import org.connectbot.terminal.PackedCells
import org.connectbot.terminal.SemanticSegment
import org.connectbot.terminal.ShapedLine
import org.connectbot.terminal.TerminalLine
import org.connectbot.terminal.cursorBounds
import org.connectbot.terminal.cursorLeadColumn

/**
 * One tile's terminal for the GL desktop, on the CPU (docs/rendering.md, "The GL desktop"): its
 * cells as instance data, in one slot per row.
 *
 * Each cell has a background and a glyph instance at a fixed place in its row's slot, in pixels
 * relative to the row's top-left corner, so the GPU draws a slot at whichever row [rowOfSlot] gives
 * it. A row whose cells (the same [PackedCells]) already fill a slot keeps that slot: a scroll
 * builds and uploads only the rows it exposes, and moved rows only change their slot's row.
 *
 * An instance is [FLOATS] floats: x, y, width, height (layout pixels); u0, v0, u1, v1 (atlas
 * texels); red, green, blue, alpha (premultiplied; alpha -1 for a glyph that keeps its own colors).
 * A third lane holds each cell's decorations (underlines, strikethrough, a link's underline),
 * stretched across exactly the cell so neighbours' lines join; box-drawing and block characters
 * draw over exactly their cells.
 *
 * A row of box cells joins a vertical dash above or below it, so its slot is also keyed on that
 * row's cells; one whose dashes or shading align to the screen down
 * ([TerminalGlBoxPattern.periodY]) draws only at the row it was built for.
 */
internal class TerminalGlTile {
    var rows = 0
        private set

    var columns = 0
        private set

    /** The slot each row draws. */
    private var slotOfRow = IntArray(0)

    /** The row each slot draws at. */
    var rowOfSlot = IntArray(0)
        private set

    /** Background instances, [columns] per slot. */
    var backgrounds = FloatArray(0)
        private set

    /** Glyph instances, [columns] per slot. */
    var glyphs = FloatArray(0)
        private set

    /** Decoration instances, [columns] per slot. */
    var decorations = FloatArray(0)
        private set

    /**
     * A pending dead key's glyph over the cursor's cell, plain, in the cell's text color: a glyph
     * instance, then its row. Null with none, or no ink or room.
     */
    var deadKey: FloatArray? = null
        private set

    /** Whether any slot has decorations: without, the GPU skips their lane. */
    val decorated: Boolean
        get() = !decoratedSlots.isEmpty

    /** Slots the last [update] built, for the GPU copy to upload. */
    val uploads = BitSet()

    /** Rows whose pixels the last [update] changed. */
    val damagedRows = BitSet()

    /**
     * Whether the last [update] laid every slot out again, so every slot uploads and every row
     * redraws.
     */
    var rebuilt = false
        private set

    private var slotCells = arrayOfNulls<PackedCells>(0)
    private var slotSegments = arrayOfNulls<List<SemanticSegment>>(0)
    private var slotAbove = arrayOfNulls<PackedCells>(0)
    private var slotBelow = arrayOfNulls<PackedCells>(0)
    private var slotShaped = arrayOfNulls<ShapedLine>(0)

    /** The row a slot was built for when it can draw only there, else -1. */
    private var slotRow = IntArray(0)
    private var rowCells = arrayOfNulls<PackedCells>(0)
    private var rowSegments = arrayOfNulls<List<SemanticSegment>>(0)
    private var rowAbove = arrayOfNulls<PackedCells>(0)
    private var rowBelow = arrayOfNulls<PackedCells>(0)
    private var rowShaped = arrayOfNulls<ShapedLine>(0)

    // Each row's shaped layout for this update, when its paragraph needs shaping.
    private var shapes = arrayOfNulls<ShapedLine>(0)
    private var autoDetectUrls = false
    private var metrics: TerminalGlMetrics? = null
    private var atlas: TerminalGlAtlas? = null
    private var generation = -1
    private val claimed = BitSet()
    private val decoratedSlots = BitSet()

    // The neighbours' dashes each box cell of the row being built joins.
    private var boxDashes = IntArray(0)
    private val slotsByCells = IdentityHashMap<PackedCells, Int>()
    private var nextSameCells = IntArray(0)
    private var slots = IntArray(0)

    /** [row]'s shaped layout as last updated, or null. */
    fun shaped(row: Int): ShapedLine? = shapes.getOrNull(row)

    /** Whether the instances point at [atlas]'s glyphs as they are now. */
    fun builtAgainst(atlas: TerminalGlAtlas) =
        atlas === this.atlas && atlas.generation == generation

    /**
     * Brings the instances up to [lines], [columns] wide, drawn at [metrics] from [atlas]. Tiles
     * update through [updateGlTiles], so none is left pointing at glyphs the atlas has since
     * dropped, its own earlier slots included.
     */
    fun update(
        lines: List<TerminalLine>,
        columns: Int,
        metrics: TerminalGlMetrics,
        atlas: TerminalGlAtlas,
        autoDetectUrls: Boolean = false,
        shaped: (Int) -> ShapedLine? = { null },
        deadKey: TerminalGlDeadKey? = null,
    ) {
        uploads.clear()
        damagedRows.clear()
        rebuilt =
            lines.size != rows ||
                columns != this.columns ||
                metrics != this.metrics ||
                !builtAgainst(atlas) ||
                autoDetectUrls != this.autoDetectUrls
        this.autoDetectUrls = autoDetectUrls
        if (rebuilt) layOut(lines.size, columns, metrics, atlas)
        for (row in 0 until rows) shapes[row] = shaped(row)
        assignSlots(lines, atlas)
        if (rebuilt) {
            uploads.set(0, rows)
            damagedRows.set(0, rows)
        }
        this.deadKey = deadKey?.let { deadKeyGlyph(lines, it, atlas) }
    }

    /**
     * [key]'s glyph over its cell, in the cell's text color (its background's, reversed), plain, at
     * its visual column.
     */
    private fun deadKeyGlyph(
        lines: List<TerminalLine>,
        key: TerminalGlDeadKey,
        atlas: TerminalGlAtlas,
    ): FloatArray? {
        val m = metrics!!
        val line = lines.getOrNull(key.row) ?: return null
        if (key.col !in 0 until line.cells.size) return null
        val cells = line.cells
        val lead = cursorLeadColumn(line, key.col)
        val color =
            if (cells.flags(lead) and REVERSE != 0) cells.background(lead)
            else cells.foreground(lead)
        val chars = Character.toChars(key.codePoint)
        val dead =
            PackedCells.from(listOf(TerminalLine.Cell(chars[0], chars.drop(1), color, color)))
        val visual = shapes.getOrNull(key.row)?.visualColumn(lead) ?: lead
        val instance = FloatArray(FLOATS + 1)
        if (!plainGlyph(instance, 0, dead, 0, visual * m.cellWidth, color.toArgb(), m, atlas))
            return null
        instance[FLOATS] = key.row.toFloat()
        return instance
    }

    private fun layOut(
        rows: Int,
        columns: Int,
        metrics: TerminalGlMetrics,
        atlas: TerminalGlAtlas,
    ) {
        if (backgrounds.size != rows * columns * FLOATS) {
            backgrounds = FloatArray(rows * columns * FLOATS)
            glyphs = FloatArray(rows * columns * FLOATS)
            decorations = FloatArray(rows * columns * FLOATS)
        }
        if (rows != slotOfRow.size) {
            slotOfRow = IntArray(rows)
            rowOfSlot = IntArray(rows)
            slotCells = arrayOfNulls(rows)
            slotSegments = arrayOfNulls(rows)
            slotAbove = arrayOfNulls(rows)
            slotBelow = arrayOfNulls(rows)
            slotShaped = arrayOfNulls(rows)
            shapes = arrayOfNulls(rows)
            slotRow = IntArray(rows)
            rowCells = arrayOfNulls(rows)
            rowSegments = arrayOfNulls(rows)
            rowAbove = arrayOfNulls(rows)
            rowBelow = arrayOfNulls(rows)
            rowShaped = arrayOfNulls(rows)
            nextSameCells = IntArray(rows)
            slots = IntArray(rows)
        }
        this.rows = rows
        this.columns = columns
        this.metrics = metrics
        this.atlas = atlas
        generation = atlas.generation
        slotOfRow.fill(-1)
        rowOfSlot.fill(-1)
        decoratedSlots.clear()
        slotCells.fill(null)
        slotAbove.fill(null)
        slotBelow.fill(null)
        slotShaped.fill(null)
        slotRow.fill(-1)
        rowCells.fill(null)
        rowSegments.fill(null)
        rowAbove.fill(null)
        rowBelow.fill(null)
        rowShaped.fill(null)
    }

    private fun assignSlots(lines: List<TerminalLine>, atlas: TerminalGlAtlas) {
        claimed.clear()
        slots.fill(-1)
        // Rows showing the same cells (and links, and joined dashes) as before keep their slots.
        for (row in 0 until rows) {
            val slot = slotOfRow[row]
            if (
                slot >= 0 &&
                    lines[row].cells === rowCells[row] &&
                    slotCells[slot] === rowCells[row] &&
                    fits(slot, lines, row)
            ) {
                slots[row] = slot
                claimed.set(slot)
            }
        }
        // Rows whose cells fill another slot take it; slots holding the same cells chain through
        // nextSameCells.
        slotsByCells.clear()
        for (slot in rows - 1 downTo 0) {
            val cells = slotCells[slot] ?: continue
            nextSameCells[slot] = slotsByCells.put(cells, slot) ?: -1
        }
        for (row in 0 until rows) {
            if (slots[row] >= 0) continue
            var slot = slotsByCells[lines[row].cells] ?: -1
            while (slot >= 0 && (claimed.get(slot) || !fits(slot, lines, row))) slot =
                nextSameCells[slot]
            if (slot >= 0) {
                slots[row] = slot
                claimed.set(slot)
            }
        }
        // The rest build into the slots left over.
        var free = claimed.nextClearBit(0)
        for (row in 0 until rows) {
            if (slots[row] >= 0) continue
            slots[row] = free
            claimed.set(free)
            build(free, lines, row, atlas)
            free = claimed.nextClearBit(free + 1)
        }
        // The same cells, links and joined dashes draw the same pixels from any slot they fit, so
        // only new ones damage a row.
        for (row in 0 until rows) {
            val cells = lines[row].cells
            val segments = lines[row].semanticSegments
            val slot = slots[row]
            if (
                cells !== rowCells[row] ||
                    segments != rowSegments[row] ||
                    slotAbove[slot] !== rowAbove[row] ||
                    slotBelow[slot] !== rowBelow[row] ||
                    slotShaped[slot] !== rowShaped[row] ||
                    uploads.get(slot)
            ) {
                damagedRows.set(row)
            }
            rowCells[row] = cells
            rowSegments[row] = segments
            rowAbove[row] = slotAbove[slot]
            rowBelow[row] = slotBelow[slot]
            rowShaped[row] = slotShaped[slot]
            slotOfRow[row] = slots[row]
            rowOfSlot[slots[row]] = row
        }
    }

    /** Whether [slot]'s instances draw [row] of [lines], given it holds the row's cells. */
    private fun fits(slot: Int, lines: List<TerminalLine>, row: Int): Boolean =
        slotSegments[slot] == lines[row].semanticSegments &&
            slotAbove[slot] === joined(lines, row, row - 1) &&
            slotBelow[slot] === joined(lines, row, row + 1) &&
            slotShaped[slot] === shapes[row] &&
            (slotRow[slot] < 0 || slotRow[slot] == row)

    /** [neighbour]'s cells when [row]'s box cells can join its vertical dashes, or null. */
    private fun joined(lines: List<TerminalLine>, row: Int, neighbour: Int): PackedCells? =
        if (
            neighbour in lines.indices &&
                lines[row].cells.hasBoxDrawing() &&
                lines[neighbour].cells.hasVerticalDash()
        ) {
            lines[neighbour].cells
        } else {
            null
        }

    private fun build(slot: Int, lines: List<TerminalLine>, row: Int, atlas: TerminalGlAtlas) {
        val m = metrics!!
        val line = lines[row]
        val cells = line.cells
        slotCells[slot] = cells
        slotSegments[slot] = line.semanticSegments
        slotAbove[slot] = joined(lines, row, row - 1)
        slotBelow[slot] = joined(lines, row, row + 1)
        val shaped = shapes[row]
        slotShaped[slot] = shaped
        slotRow[slot] = -1
        uploads.set(slot)
        val start = slot * columns * FLOATS
        backgrounds.fill(0f, start, start + columns * FLOATS)
        glyphs.fill(0f, start, start + columns * FLOATS)
        decorations.fill(0f, start, start + columns * FLOATS)
        decoratedSlots.clear(slot)
        // Box cells whose dashes or shading line up down the screen tie the slot to this row; there
        // they take the row's own whole pixels, which can differ by one from row to row.
        // A shaped row's cells show where their visual columns fall, and a history line can be
        // wider than the tile.
        val limit = if (shaped == null) minOf(cells.size, columns) else cells.size
        val boxes = cells.hasBoxDrawing()
        if (boxes) {
            if (boxDashes.size < limit) boxDashes = IntArray(limit)
            val above = slotAbove[slot]?.let { lines[row - 1] }
            val below = slotBelow[slot]?.let { lines[row + 1] }
            for (col in 0 until limit) {
                val box = cells.boxCode(col)
                if (box < 0) continue
                boxDashes[col] = boxNeighbourDashes(cells, col, above, below)
                val joined = TerminalGlBoxPattern.dashes(box.toChar(), boxDashes[col])
                if (
                    TerminalGlBoxPattern.periodY(
                        box.toChar(),
                        joined,
                        m.cellWidth * m.scale * cells.width(col),
                    ) > 1
                )
                    slotRow[slot] = row
            }
        }
        val rowTop = row * m.cellHeight
        val rowHeight =
            if (slotRow[slot] == row) TerminalGlSnap.span(rowTop, (row + 1) * m.cellHeight, m.scale)
            else floor(m.cellHeight * m.scale).toInt()
        for (col in 0 until limit) {
            val width = cells.width(col)
            if (width == 0) continue
            val flags = cells.flags(col)
            val reverse = flags and REVERSE != 0
            // A shaped row lays its cells out in visual order, as drawLine does.
            val visual = shaped?.visualColumn(col) ?: col
            if (visual >= columns) continue
            val x = visual * m.cellWidth
            // Ends to the bit where the next cell starts (x + across rounds back to it), so
            // neighbours meet without a seam.
            val across = (visual + width) * m.cellWidth - x
            val at = start + visual * FLOATS
            if (reverse || flags and CellData.DEFAULT_BACKGROUND == 0) {
                val back = if (reverse) cells.foreground(col) else cells.background(col)
                put(
                    backgrounds,
                    at,
                    x,
                    0f,
                    across,
                    m.cellHeight,
                    0f,
                    0f,
                    0f,
                    0f,
                    back.toArgb(),
                    false,
                )
            }
            val fore = if (reverse) cells.background(col) else cells.foreground(col)
            // A link's underline, as the Canvas renderer draws one under OSC 8 (and, when enabled,
            // plain-text) links.
            val kind =
                TerminalGlDecoration.of(flags, line.getHyperlinkUrlAt(col, autoDetectUrls) != null)
            atlas.decoration(kind, width, m)?.let { d ->
                decoratedSlots.set(slot)
                put(
                    decorations,
                    at,
                    x,
                    d.offsetY / m.scale,
                    across,
                    d.height / m.scale,
                    d.u.toFloat(),
                    d.v.toFloat(),
                    (d.u + d.width).toFloat(),
                    (d.v + d.height).toFloat(),
                    fore.toArgb(),
                    false,
                )
            }
            // Image placeholders draw as images, not text (as in the Canvas renderer).
            if (cells.blank(col) || cells.placeholder(col)) continue
            val box = if (boxes) cells.boxCode(col) else -1
            if (box >= 0) {
                val glyph =
                    atlas.box(
                        box.toChar(),
                        width,
                        boxDashes[col],
                        TerminalGlSnap.edge(0f, x, m.scale),
                        TerminalGlSnap.edge(0f, rowTop, m.scale),
                        TerminalGlSnap.span(x, x + across, m.scale),
                        rowHeight,
                        m,
                    ) ?: continue
                put(
                    glyphs,
                    at,
                    x,
                    0f,
                    across,
                    m.cellHeight,
                    glyph.u.toFloat(),
                    glyph.v.toFloat(),
                    (glyph.u + glyph.width).toFloat(),
                    (glyph.v + glyph.height).toFloat(),
                    fore.toArgb(),
                    false,
                )
                continue
            }
            val shapedGlyph = shaped?.let { atlas.shaped(it, cells, col, m) }
            if (shaped != null && shapedGlyph !== TerminalGlAtlas.PLAIN) {
                val glyph = shapedGlyph ?: continue
                put(
                    glyphs,
                    at,
                    x + glyph.offsetX / m.scale,
                    glyphTop(glyph, m),
                    glyph.width / m.scale,
                    glyph.height / m.scale,
                    glyph.u.toFloat(),
                    glyph.v.toFloat(),
                    (glyph.u + glyph.width).toFloat(),
                    (glyph.v + glyph.height).toFloat(),
                    fore.toArgb(),
                    glyph.color,
                )
                continue
            }
            plainGlyph(glyphs, at, cells, col, x, fore.toArgb(), m, atlas)
        }
    }

    /**
     * [cells]' glyph at [col], unshaped, as an instance at [at] in [data] for a cell [x] layout
     * pixels into its row, in [argb]; false for no ink or no room.
     */
    private fun plainGlyph(
        data: FloatArray,
        at: Int,
        cells: PackedCells,
        col: Int,
        x: Float,
        argb: Int,
        m: TerminalGlMetrics,
        atlas: TerminalGlAtlas,
    ): Boolean {
        // Linear text falls between pixels a quarter pixel at a time, as Skia places it across: the
        // raster draws at its cell's quarter, and its quad sits on the whole pixel to the cell's
        // left.
        val device = x * m.scale
        var anchor = floor(device)
        var phase = if (m.linear) floor((device - anchor) * 4 + 0.5f).toInt() else 0
        if (!m.linear) anchor = floor(device + 0.5f)
        if (phase == 4) {
            anchor += 1
            phase = 0
        }
        val glyph = atlas.glyph(cells, col, m, phase) ?: return false
        put(
            data,
            at,
            (anchor + glyph.offsetX) / m.scale,
            glyphTop(glyph, m),
            glyph.width / m.scale,
            glyph.height / m.scale,
            glyph.u.toFloat(),
            glyph.v.toFloat(),
            (glyph.u + glyph.width).toFloat(),
            (glyph.v + glyph.height).toFloat(),
            argb,
            glyph.color,
        )
        return true
    }

    /**
     * Where [glyph]'s quad starts below its cell's top: hung from the baseline, so the GPU's
     * rounding puts the raster's own baseline row on the pixel Skia rounds the row's baseline to,
     * whatever the row's fraction or the scale the raster was made at.
     */
    private fun glyphTop(glyph: TerminalGlGlyph, m: TerminalGlMetrics): Float =
        m.baseline - glyph.baseline / m.scale

    private fun put(
        data: FloatArray,
        at: Int,
        x: Float,
        y: Float,
        width: Float,
        height: Float,
        u0: Float,
        v0: Float,
        u1: Float,
        v1: Float,
        argb: Int,
        ownColors: Boolean,
    ) {
        val alpha = (argb ushr 24) / 255f
        data[at] = x
        data[at + 1] = y
        data[at + 2] = width
        data[at + 3] = height
        data[at + 4] = u0
        data[at + 5] = v0
        data[at + 6] = u1
        data[at + 7] = v1
        data[at + 8] = ((argb ushr 16) and 0xFF) / 255f * alpha
        data[at + 9] = ((argb ushr 8) and 0xFF) / 255f * alpha
        data[at + 10] = (argb and 0xFF) / 255f * alpha
        data[at + 11] = if (ownColors) -1f else alpha
    }

    companion object {
        const val FLOATS = 12
        private const val REVERSE = 32
    }
}

/**
 * One frame's updates of [tiles], which share [atlas]: each [update]s against it, and a tile that
 * built slots before the atlas started again (it does so at most once a frame, perhaps while that
 * very tile was updating) updates once more, against the new generation. Every tile drawn this
 * frame is passed, changed or not, and only through here does the atlas start a new frame.
 */
internal fun updateGlTiles(
    atlas: TerminalGlAtlas,
    tiles: List<TerminalGlTile>,
    update: (TerminalGlTile) -> Unit,
) {
    atlas.beginFrame()
    tiles.forEach(update)
    tiles.forEach { if (!it.builtAgainst(atlas)) update(it) }
}

/** A dead key [codePoint] pending at the cursor, ([row], [col]) of the screen. */
internal data class TerminalGlDeadKey(val row: Int, val col: Int, val codePoint: Int)

/**
 * The cursor over [line]'s cell at [col] on [row], in the shape termlib's [cursorBounds] gives it
 * (a block, underline, or bar, across a wide cell): an instance in row-local pixels, white (it
 * inverts what is under it), then its row.
 */
internal fun terminalGlCursor(
    line: TerminalLine,
    row: Int,
    col: Int,
    shape: CursorShape,
    metrics: TerminalGlMetrics,
    shaped: ShapedLine? = null,
): FloatArray {
    val lead = cursorLeadColumn(line, col)
    // In a shaped row, the cursor sits at the cell's visual column, and a bar sits on the cell's
    // leading side.
    val bounds =
        cursorBounds(
            0,
            shaped?.visualColumn(lead) ?: lead,
            line.cells.width(lead).coerceAtLeast(1),
            metrics.cellWidth,
            metrics.cellHeight,
            shape,
            rtl = shaped?.resolvedRtl(lead) == true,
        )
    return floatArrayOf(
        bounds.left,
        bounds.top,
        bounds.width(),
        bounds.height(),
        0f,
        0f,
        0f,
        0f,
        1f,
        1f,
        1f,
        1f,
        row.toFloat(),
    )
}

/**
 * Where the GPU puts an instance's pixels: the vertex shader's arithmetic (TerminalGlRenderer's
 * VERTEX), which the tiles, rasters, and scene place their pixels by. The terminal's corner and
 * each edge within it snap to whole surface pixels apart, so a raster the quad's size lands a texel
 * a pixel, and a cell keeps its size and pattern phase wherever the tile sits. The test fixtures'
 * software replay adds the shader's row ends and texel lookups.
 */
internal object TerminalGlSnap {
    /**
     * A quad's edge [local] layout pixels from a terminal whose corner is at [origin], [scale]
     * surface pixels each. An edge on a half pixel rounds up, as Skia rounds. Scaled (during a
     * gesture), [BIAS] keeps float error in the scaling from rounding one of a row's quads down and
     * another up; at rest there is no scaling, so no bias either.
     */
    fun edge(origin: Float, local: Float, scale: Float): Int =
        floor(origin + 0.5f).toInt() +
            floor(local * scale + 0.5f + (if (scale == 1f) 0f else BIAS)).toInt()

    const val BIAS = 1f / 1024

    /**
     * The surface pixels a cell from [start] to [end] layout pixels covers at [scale], wherever its
     * terminal sits.
     */
    fun span(start: Float, end: Float, scale: Float): Int =
        edge(0f, end, scale) - edge(0f, start, scale)
}

/**
 * The dashes a box cell at [col] joins, as drawLine finds them: its left, right, upper, and lower
 * neighbours' dash kinds (horizontal dashes beside it, vertical ones above and below), two bits
 * each.
 */
internal fun boxNeighbourDashes(
    cells: PackedCells,
    col: Int,
    above: TerminalLine?,
    below: TerminalLine?,
): Int =
    boxDashKind(cells.boxCode(col - 1), true) or
        (boxDashKind(cells.boxCode(col + 1), true) shl 2) or
        (boxDashKind(above?.cells?.boxCode(col) ?: -1, false) shl 4) or
        (boxDashKind(below?.cells?.boxCode(col) ?: -1, false) shl 6)

/**
 * [col]'s box-drawing or block character's code, as [PackedCells.boxCharacter] finds it (without
 * boxing it), or -1.
 */
internal fun PackedCells.boxCode(col: Int): Int {
    if (col !in 0 until size) return -1
    val code = singleCodePoint(col)
    return if (code in 0x2500..0x259F) code else -1
}

/**
 * [code]'s dash kind along the axis: 1 for two dashes a cell, 2 for three, 3 for four; 0 for none.
 */
internal fun boxDashKind(code: Int, horizontal: Boolean): Int =
    when (code) {
        in if (horizontal) 0x254C..0x254D else 0x254E..0x254F -> 1
        in if (horizontal) 0x2504..0x2505 else 0x2506..0x2507 -> 2
        in if (horizontal) 0x2508..0x2509 else 0x250A..0x250B -> 3
        else -> 0
    }
