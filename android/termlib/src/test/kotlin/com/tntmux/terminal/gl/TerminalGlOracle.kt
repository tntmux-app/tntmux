package com.tntmux.terminal.gl

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import com.tntmux.terminal.termlib.TerminalGlImageForTesting
import com.tntmux.terminal.termlib.layoutIfShaped
import com.tntmux.terminal.termlib.softwareQuads
import com.tntmux.terminal.termlib.softwareTerminal
import com.tntmux.terminal.termlib.testCells
import kotlin.math.roundToInt
import org.connectbot.terminal.CellData
import org.connectbot.terminal.TerminalLine
import org.connectbot.terminal.TerminalScreenState
import org.connectbot.terminal.TerminalSnapshot
import org.connectbot.terminal.TerminalTextPaint
import org.connectbot.terminal.drawLine

/*
 * The pixel tests' oracle comparisons: what the GL renderer draws, through the software replay,
 * against what the Canvas reference draws (TerminalCanvasReference.kt and TerminalRunGlyphs.kt).
 */

/** Snap shared background edges, never glyph geometry, to avoid antialiased seams. */
internal fun DrawScope.drawCellBackground(
    color: Color,
    start: Float,
    end: Float,
    y: Float,
    bottom: Float,
) {
    val left = start.roundToInt().toFloat()
    val top = y.roundToInt().toFloat()
    drawRect(color, Offset(left, top), Size(end.roundToInt() - left, bottom.roundToInt() - top))
}

/**
 * Pixels where the GL atlas's raster of [cluster] (one cell, two columns when [wide], with [flags])
 * differs from the Canvas renderer's drawing of that cell (drawLine, white on nothing) at
 * [fontPixels], both premultiplied, and whether the raster kept its own colors: (differing, color).
 */
fun terminalGlRasterMismatchesForTesting(
    cluster: String,
    flags: Int = 0,
    wide: Boolean = false,
    fontPixels: Float = 32f,
    linear: Boolean = true,
): Pair<Int, Boolean> {
    val typeface = android.graphics.Typeface.MONOSPACE
    val cells =
        testCells(
            listOf(cluster),
            0xFFFFFFFF.toInt(),
            0xFF000000.toInt(),
            flags or CellData.DEFAULT_BACKGROUND,
            if (wide) setOf(cluster) else emptySet(),
        )
    // The cell as a GL slot measures it: fractional when linear, else from the paint.
    val metrics = TerminalGlRenderer.cellMetrics(fontPixels, linear)
    val raster = TerminalGlPaintRasterizer(typeface).rasterize(cells, 0, metrics, 0)
    val pad = TerminalGlPaintRasterizer.padding(fontPixels)
    val width = kotlin.math.ceil(metrics.cellWidth * cells.width(0)).toInt() + pad * 2
    val height = kotlin.math.ceil(metrics.cellHeight).toInt() + pad * 2
    // The Canvas renderer's glyph pass for a row holding just this cell.
    val drawn =
        android.graphics.Bitmap.createBitmap(
            width,
            height,
            android.graphics.Bitmap.Config.ARGB_8888,
        )
    val canvas = android.graphics.Canvas(drawn)
    canvas.translate(pad.toFloat(), pad.toFloat())
    val paint =
        TerminalTextPaint(typeface, fontPixels).apply {
            if (linear) {
                isLinearText = true
                isSubpixelText = true
            }
        }
    androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(
        androidx.compose.ui.unit.Density(1f),
        androidx.compose.ui.unit.LayoutDirection.Ltr,
        androidx.compose.ui.graphics.Canvas(canvas),
        androidx.compose.ui.geometry.Size(width.toFloat(), height.toFloat()),
    ) {
        drawLine(
            TerminalLine(0, cells),
            0,
            metrics.cellWidth,
            metrics.cellHeight,
            metrics.baseline,
            paint,
            android.graphics.Paint(),
            androidx.compose.ui.graphics.Color.White,
            androidx.compose.ui.graphics.Color.Black,
            null,
            backgroundsOnly = false,
        )
    }
    val expected = IntArray(width * height)
    drawn.getPixels(expected, 0, width, 0, 0, width, height)
    val actual = IntArray(width * height)
    if (raster != null)
        for (y in 0 until raster.height) for (x in 0 until raster.width) {
            val tx = pad - raster.originX + x
            val ty = pad - raster.originY + y
            if (tx in 0 until width && ty in 0 until height)
                actual[ty * width + tx] = raster.pixels[y * raster.width + x]
        }
    fun premultiplied(p: Int): Int {
        val a = p ushr 24
        fun c(shift: Int) = (((p ushr shift) and 0xFF) * a + 127) / 255
        return (a shl 24) or (c(16) shl 16) or (c(8) shl 8) or c(0)
    }
    return expected.indices.count { premultiplied(expected[it]) != actual[it] } to
        (raster?.color == true)
}

/**
 * Each pixel row's coverage (0-255) down the middle of a cell decorated with [flags] (underline
 * style in bits 1-2, strikethrough 128), or its most anywhere along the row with [wholeRows], drawn
 * by the GL atlas (its raster at its origin) and by drawLine, at [fontPixels], over the cell and
 * the row below it: (GL, Canvas).
 */
fun terminalGlDecorationProfilesForTesting(
    flags: Int,
    fontPixels: Float = 30f,
    wholeRows: Boolean = false,
): Pair<List<Int>, List<Int>> {
    val typeface = android.graphics.Typeface.MONOSPACE
    val metrics = TerminalGlRenderer.cellMetrics(fontPixels, linear = true)
    val raster =
        TerminalGlPaintRasterizer(typeface)
            .decoration(TerminalGlDecoration.of(flags, false), 1, metrics)!!
    val cells =
        testCells(
            listOf(" "),
            0xFFFFFFFF.toInt(),
            0xFF000000.toInt(),
            flags or CellData.DEFAULT_BACKGROUND,
            emptySet(),
        )
    val width = raster.width
    val height = kotlin.math.ceil(metrics.cellHeight * 2).toInt()
    val drawn =
        android.graphics.Bitmap.createBitmap(
            width,
            height,
            android.graphics.Bitmap.Config.ARGB_8888,
        )
    val paint =
        TerminalTextPaint(typeface, fontPixels).apply {
            isLinearText = true
            isSubpixelText = true
        }
    val underline =
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = 1f
        }
    androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(
        androidx.compose.ui.unit.Density(1f),
        androidx.compose.ui.unit.LayoutDirection.Ltr,
        androidx.compose.ui.graphics.Canvas(android.graphics.Canvas(drawn)),
        androidx.compose.ui.geometry.Size(width.toFloat(), height.toFloat()),
    ) {
        drawLine(
            TerminalLine(0, cells),
            0,
            metrics.cellWidth,
            metrics.cellHeight,
            metrics.baseline,
            paint,
            underline,
            androidx.compose.ui.graphics.Color.White,
            androidx.compose.ui.graphics.Color.Black,
            null,
            backgroundsOnly = false,
        )
    }
    val columns = if (wholeRows) 0 until width else width / 2..width / 2
    fun gl(y: Int): Int {
        val row = y + raster.originY
        return if (row in 0 until raster.height)
            columns.maxOf { raster.pixels[row * width + it] ushr 24 }
        else 0
    }
    return (0 until height).map(::gl) to
        (0 until height).map { y -> columns.maxOf { drawn.getPixel(it, y) ushr 24 } }
}

/**
 * [rows] of text, white on the default black, in cells [cellWidth] by [cellHeight] at [fontPixels]
 * (one device pixel a layout pixel): as the GL renderer draws them, through its tile, atlas and
 * rasteriser and the shader's arithmetic ([TerminalGlSnap]), with the terminal's corner at
 * ([originX], [originY]); and as drawLine draws them, with each row's neighbours. (GL, Canvas).
 * Text is linear and sub-pixel, as at a fixed size, unless [linear] is false; the terminal draws at
 * [scale] device pixels a layout pixel (drawLine under a layer scaled as much).
 */
fun terminalGlImagesForTesting(
    rows: List<String>,
    cellWidth: Float,
    cellHeight: Float,
    fontPixels: Float = 16f,
    originX: Float = 0f,
    originY: Float = 0f,
    linear: Boolean = true,
    scale: Float = 1f,
    baseline: Float = cellHeight * 0.8f,
): Pair<TerminalGlImageForTesting, TerminalGlImageForTesting> {
    val typeface = android.graphics.Typeface.MONOSPACE
    val lines = rows.mapIndexed { row, text ->
        TerminalLine(
            row,
            testCells(
                text.codePoints().toArray().map { String(Character.toChars(it)) },
                0xFFFFFFFF.toInt(),
                0xFF000000.toInt(),
                CellData.DEFAULT_BACKGROUND,
                emptySet(),
            ),
        )
    }
    val columns = lines.maxOf { it.cells.size }
    val metrics = TerminalGlMetrics(fontPixels, cellWidth, cellHeight, baseline, scale, linear)
    val atlasSize = 2048
    val atlas = TerminalGlAtlas(atlasSize, TerminalGlPaintRasterizer(typeface))
    val tile = TerminalGlTile()
    // Rows that need shaping lay out over their paragraphs, for both renderers.
    val shaping =
        TerminalTextPaint(typeface, fontPixels).apply {
            isLinearText = linear
            isSubpixelText = linear
        }
    val view =
        TerminalGlView(TerminalSnapshot.empty(lines.size, columns).copy(lines = lines), 0, lines)
    val shaped = TerminalGlShaper(shaping).layouts(view, cellWidth)
    updateGlTiles(atlas, listOf(tile)) {
        it.update(lines, columns, metrics, atlas, shaped = shaped)
    }
    val texture = IntArray(atlasSize * atlasSize)
    for (upload in atlas.pending) for (y in 0 until upload.raster.height) for (x in
        0 until upload.raster.width) {
        texture[(upload.y + y) * atlasSize + upload.x + x] =
            upload.raster.pixels[y * upload.raster.width + x]
    }
    val width = kotlin.math.ceil(originX + columns * cellWidth * scale).toInt() + 1
    val height = kotlin.math.ceil(originY + rows.size * cellHeight * scale).toInt() + 1
    val gl = IntArray(width * height) { 0xFF000000.toInt() }
    softwareTerminal(
        gl,
        width,
        height,
        tile,
        originX,
        originY,
        cellHeight,
        scale,
        texture,
        atlasSize,
        intArrayOf(0, 0, width, height),
    )
    // The Canvas reference renderer's own layout, which it gets from a screen state and a paint of
    // its own.
    val screen = TerminalScreenState(view.snapshot)
    val reference =
        TerminalTextPaint(typeface, fontPixels).apply {
            isLinearText = linear
            isSubpixelText = linear
        }
    val canvasWidth = kotlin.math.ceil(columns * cellWidth * scale).toInt()
    val canvasHeight = kotlin.math.ceil(rows.size * cellHeight * scale).toInt()
    val drawn =
        android.graphics.Bitmap.createBitmap(
            canvasWidth,
            canvasHeight,
            android.graphics.Bitmap.Config.ARGB_8888,
        )
    drawn.eraseColor(0xFF000000.toInt())
    val paint =
        TerminalTextPaint(typeface, fontPixels).apply {
            isLinearText = linear
            isSubpixelText = linear
        }
    // The Canvas reference renderer under a layer scaled [scale] times, as a zoomed tile draws.
    androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(
        androidx.compose.ui.unit.Density(1f),
        androidx.compose.ui.unit.LayoutDirection.Ltr,
        androidx.compose.ui.graphics.Canvas(
            android.graphics.Canvas(drawn).apply { scale(scale, scale) },
        ),
        androidx.compose.ui.geometry.Size(canvasWidth / scale, canvasHeight / scale),
    ) {
        for ((row, line) in lines.withIndex()) {
            drawLine(
                line,
                row,
                cellWidth,
                cellHeight,
                metrics.baseline,
                paint,
                android.graphics.Paint(),
                androidx.compose.ui.graphics.Color.White,
                androidx.compose.ui.graphics.Color.Black,
                null,
                backgroundsOnly = false,
                aboveLine = lines.getOrNull(row - 1),
                belowLine = lines.getOrNull(row + 1),
                shapedLine = reference.layoutIfShaped(screen, row, cellWidth),
            )
        }
    }
    val canvas = IntArray(canvasWidth * canvasHeight)
    drawn.getPixels(canvas, 0, canvasWidth, 0, 0, canvasWidth, canvasHeight)
    return TerminalGlImageForTesting(width, height, gl) to
        TerminalGlImageForTesting(canvasWidth, canvasHeight, canvas)
}

/**
 * [text]'s row with a dead key [codePoint] pending at [col], white on black ([reverse]d with its
 * flag), in cells [cellWidth] by [cellHeight] at [fontPixels]: as the GL renderer draws the row and
 * the dead key's instance ([TerminalGlTile.deadKey], through the atlas and the shader's
 * arithmetic), and as the Canvas reference renderer draws the row (drawLine), with the dead key's
 * text over it, plain, in the cell's text color, at its baseline. The cursor's inversion over both
 * is left out. (GL, Canvas).
 */
fun terminalGlDeadKeyImagesForTesting(
    text: String,
    col: Int,
    codePoint: Int,
    reverse: Boolean = false,
    cellWidth: Float = 10.5f,
    cellHeight: Float = 21.25f,
    fontPixels: Float = 17f,
): Pair<TerminalGlImageForTesting, TerminalGlImageForTesting> {
    val typeface = android.graphics.Typeface.MONOSPACE
    val clusters = text.codePoints().toArray().map { String(Character.toChars(it)) }
    val line =
        TerminalLine(
            0,
            testCells(
                clusters,
                0xFFFFFFFF.toInt(),
                0xFF000000.toInt(),
                CellData.DEFAULT_BACKGROUND or (if (reverse) 32 else 0),
                emptySet(),
            ),
        )
    val columns = line.cells.size
    val metrics = TerminalGlMetrics(fontPixels, cellWidth, cellHeight, cellHeight * 0.8f, 1f, true)
    val atlasSize = 2048
    val atlas = TerminalGlAtlas(atlasSize, TerminalGlPaintRasterizer(typeface))
    val tile = TerminalGlTile()
    updateGlTiles(atlas, listOf(tile)) {
        it.update(
            listOf(line),
            columns,
            metrics,
            atlas,
            deadKey = TerminalGlDeadKey(0, col, codePoint),
        )
    }
    val texture = IntArray(atlasSize * atlasSize)
    for (upload in atlas.pending) for (y in 0 until upload.raster.height) for (x in
        0 until upload.raster.width) {
        texture[(upload.y + y) * atlasSize + upload.x + x] =
            upload.raster.pixels[y * upload.raster.width + x]
    }
    val width = kotlin.math.ceil(columns * cellWidth).toInt()
    val height = kotlin.math.ceil(cellHeight).toInt()
    val gl = IntArray(width * height) { 0xFF000000.toInt() }
    val clip = intArrayOf(0, 0, width, height)
    softwareTerminal(gl, width, height, tile, 0f, 0f, cellHeight, 1f, texture, atlasSize, clip)
    tile.deadKey?.let {
        softwareQuads(
            gl,
            width,
            height,
            it,
            listOf(0 to it[TerminalGlTile.FLOATS].toInt()),
            0f,
            0f,
            cellHeight,
            1f,
            solid = false,
            texture,
            atlasSize,
            clip,
        )
    }
    val drawn =
        android.graphics.Bitmap.createBitmap(
            width,
            height,
            android.graphics.Bitmap.Config.ARGB_8888,
        )
    drawn.eraseColor(0xFF000000.toInt())
    val paint =
        TerminalTextPaint(typeface, fontPixels).apply {
            isLinearText = true
            isSubpixelText = true
        }
    val canvas = android.graphics.Canvas(drawn)
    androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(
        androidx.compose.ui.unit.Density(1f),
        androidx.compose.ui.unit.LayoutDirection.Ltr,
        androidx.compose.ui.graphics.Canvas(canvas),
        androidx.compose.ui.geometry.Size(width.toFloat(), height.toFloat()),
    ) {
        drawLine(
            line,
            0,
            cellWidth,
            cellHeight,
            metrics.baseline,
            paint,
            android.graphics.Paint(),
            androidx.compose.ui.graphics.Color.White,
            androidx.compose.ui.graphics.Color.Black,
            null,
        )
    }
    // The dead key: the cell's text color, with no fake bold, skew, underline, or strikethrough.
    paint.color = if (reverse) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
    paint.isFakeBoldText = false
    paint.textSkewX = 0f
    paint.isUnderlineText = false
    paint.isStrikeThruText = false
    canvas.drawText(String(Character.toChars(codePoint)), col * cellWidth, metrics.baseline, paint)
    val reference = IntArray(width * height)
    drawn.getPixels(reference, 0, width, 0, 0, width, height)
    return TerminalGlImageForTesting(width, height, gl) to
        TerminalGlImageForTesting(width, height, reference)
}
