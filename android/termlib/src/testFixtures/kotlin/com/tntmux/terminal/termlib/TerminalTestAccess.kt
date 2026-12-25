/**
 * Test-only accessors for termlib host suites. Give new `*ForTesting` extensions distinct names
 * rather than parameterless overloads of functions with default arguments, because Kotlin silently
 * prefers the parameterless overload at call sites.
 */
package com.tntmux.terminal.termlib

import androidx.compose.ui.graphics.toArgb
import com.tntmux.terminal.api.SelectedRows
import com.tntmux.terminal.api.SnapshotScreen
import com.tntmux.terminal.api.TerminalScreenView
import com.tntmux.terminal.api.TerminalSelectedRows
import com.tntmux.terminal.gl.TerminalGlAtlas
import com.tntmux.terminal.gl.TerminalGlChrome
import com.tntmux.terminal.gl.TerminalGlChromeFrame
import com.tntmux.terminal.gl.TerminalGlDeadKey
import com.tntmux.terminal.gl.TerminalGlDesktopTerminal
import com.tntmux.terminal.gl.TerminalGlDesktopView
import com.tntmux.terminal.gl.TerminalGlDrawStep
import com.tntmux.terminal.gl.TerminalGlFramePlan
import com.tntmux.terminal.gl.TerminalGlHistory
import com.tntmux.terminal.gl.TerminalGlImage
import com.tntmux.terminal.gl.TerminalGlImageAtlas
import com.tntmux.terminal.gl.TerminalGlMetrics
import com.tntmux.terminal.gl.TerminalGlOccluder
import com.tntmux.terminal.gl.TerminalGlPaintRasterizer
import com.tntmux.terminal.gl.TerminalGlPlacement
import com.tntmux.terminal.gl.TerminalGlPreview
import com.tntmux.terminal.gl.TerminalGlRaster
import com.tntmux.terminal.gl.TerminalGlRasterizer
import com.tntmux.terminal.gl.TerminalGlShaper
import com.tntmux.terminal.gl.TerminalGlSnap
import com.tntmux.terminal.gl.TerminalGlTile
import com.tntmux.terminal.gl.TerminalGlView
import com.tntmux.terminal.gl.beforeCursor
import com.tntmux.terminal.gl.inputBeforeCursor
import com.tntmux.terminal.gl.terminalGlCursor
import com.tntmux.terminal.gl.updateGlTiles
import kotlin.math.abs
import org.connectbot.terminal.CellData
import org.connectbot.terminal.CursorShape
import org.connectbot.terminal.ImeInputView
import org.connectbot.terminal.PackedCells
import org.connectbot.terminal.ScrollController
import org.connectbot.terminal.SemanticSegment
import org.connectbot.terminal.SemanticType
import org.connectbot.terminal.ShapedLine
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorImpl
import org.connectbot.terminal.TerminalLine
import org.connectbot.terminal.TerminalScreenState
import org.connectbot.terminal.TerminalSnapshot
import org.connectbot.terminal.TerminalTextPaint

/** Read-only snapshot work receipts and pacing of one terminal. */
class TerminalRenderProbe internal constructor(private val terminal: TerminalEmulatorImpl) :
    AutoCloseable {
    val scheduledSnapshots: Long
        get() = synchronized(terminal.damageLock) { terminal.scheduledSnapshotCount }

    val builtSnapshots: Long
        get() = synchronized(terminal.damageLock) { terminal.sequenceNumber }

    /** The current snapshot publication interval (display rate, or the output cap). */
    val snapshotIntervalNanos: Long
        get() = synchronized(terminal.damageLock) { terminal.snapshotIntervalNanos }

    fun setSnapshotIntervalForTesting(nanos: Long, beatMilliFps: Long = 0) =
        terminal.setSnapshotInterval(nanos, beatMilliFps)

    /** This terminal's own output cap, as [setOutputLimit] set it. */
    val outputLimit: Int?
        get() = terminal.outputLimit.value

    /** Snapshots wait for the shared output beat (the cap is active). */
    val snapshotOnBeat: Boolean
        get() = synchronized(terminal.damageLock) { terminal.snapshotBeatMilliFps > 0 }

    val lastSnapshotRunNanos: Long
        get() = terminal.lastSnapshotRunNanos

    override fun close() {}
}

fun TerminalEmulator.renderProbeForTesting(): TerminalRenderProbe =
    TerminalRenderProbe(this as TerminalEmulatorImpl)

/** Whether [TerminalEmulator.close] has run: a closed terminal refuses even an empty command. */
val TerminalEmulator.isClosedForTesting: Boolean
    get() =
        try {
            (this as TerminalEmulatorImpl).enqueueCommand {}
            false
        } catch (_: IllegalStateException) {
            true
        }

/** The screen's visible rows, as the emulator last published them: their text, one a line. */
fun TerminalEmulator.visibleTextForTesting(): String {
    val implementation = this as? TerminalEmulatorImpl ?: return ""
    return implementation.snapshot.value.lines.joinToString("\n") { line ->
        line.text.trimEnd('\u0000', ' ')
    }
}

/**
 * Waits until the terminal has run the keys and text queued for it so far, on its own threads:
 * their bytes are then posted to its looper, which delivers them.
 */
fun TerminalEmulator.awaitInputForTesting() {
    (this as TerminalEmulatorImpl).commands.call {}
}

/**
 * The screen as a program plugin reads it (docs/program-plugins.md, "Where it plugs in"), from the
 * newest snapshot.
 */
fun TerminalEmulator.screenViewForTesting(): TerminalScreenView =
    SnapshotScreen((this as TerminalEmulatorImpl).snapshot.value)

/**
 * The screen's [rows] selected whole, as a program plugin's copy takes them
 * (docs/program-plugins.md, "Where it plugs in").
 */
fun TerminalEmulator.selectedRowsForTesting(rows: IntRange): TerminalSelectedRows {
    val snapshot = (this as TerminalEmulatorImpl).snapshot.value
    return SelectedRows(
        snapshot.lines.slice(rows),
        snapshot.cols,
        rows.map { 0 until snapshot.cols },
    )
}

/** The cursor as it would be drawn: (row, column), or null while the program hides it. */
fun TerminalEmulator.cursorForTesting(): Pair<Int, Int>? {
    val snapshot = (this as? TerminalEmulatorImpl)?.snapshot?.value ?: return null
    return (snapshot.cursorRow to snapshot.cursorCol).takeIf { snapshot.cursorVisible }
}

/** Each OSC 8 link as "row:text"; scrollback rows count back from -1 (the newest). */
fun TerminalEmulator.hyperlinksForTesting(): List<String> {
    val snapshot = (this as? TerminalEmulatorImpl)?.snapshot?.value ?: return emptyList()
    fun links(line: TerminalLine, row: Int) =
        line.semanticSegments
            .filter { it.semanticType == SemanticType.HYPERLINK }
            .map {
                "$row:" +
                    line.text.substring(
                        it.startCol.coerceAtMost(line.text.length),
                        it.endCol.coerceAtMost(line.text.length),
                    )
            }
    return snapshot.scrollback.withIndex().flatMap { (index, line) ->
        links(line, index - snapshot.scrollback.size)
    } + snapshot.lines.withIndex().flatMap { (row, line) -> links(line, row) }
}

/** Whether a terminal's hidden editor may show the soft keyboard, or null for another view. */
fun android.view.View.softKeyboardAllowedForTesting(): Boolean? =
    (this as? ImeInputView)?.imeAllowed

/**
 * Stands in for the keyboard layout of the key handler that [this], a terminal's hidden editor,
 * holds now: [lookup] returns what `KeyCharacterMap.get` would for a key (a dead key ORs in
 * `KeyCharacterMap.COMBINING_ACCENT`), or null for the real map's answer. A handler that another
 * emulator or other modifiers bring keeps the real map until this runs on the editor again.
 */
fun android.view.View.setTerminalKeyLookupForTesting(
    lookup: (keyCode: Int, metaState: Int) -> Int?,
) {
    val handler = (this as ImeInputView).keyboardHandler
    val real =
        (handler.unicodeCharLookup as? KeyLayoutForTesting)?.real ?: handler.unicodeCharLookup
    handler.unicodeCharLookup = KeyLayoutForTesting(lookup, real)
}

// A stand-in layout over the handler's real lookup, which a later stand-in replaces.
private class KeyLayoutForTesting(
    val lookup: (keyCode: Int, metaState: Int) -> Int?,
    val real: (deviceId: Int, keyCode: Int, metaState: Int) -> Int,
) : (Int, Int, Int) -> Int {
    override fun invoke(deviceId: Int, keyCode: Int, metaState: Int): Int =
        lookup(keyCode, metaState) ?: real(deviceId, keyCode, metaState)
}

/**
 * Tests compare scrolls that read no moved rows with upstream's path, which reads every moved row.
 */
fun setTerminalScrollOpsForTesting(enabled: Boolean) {
    TerminalScrollOps.enabled = enabled
}

/**
 * Full-width moves handled without damage, scrollback lines that reused screen cells, and cells
 * read, process-wide.
 */
fun terminalScrollOpCountsForTesting(): Triple<Long, Long, Long> =
    Triple(
        TerminalScrollOps.movesHandled.get(),
        TerminalScrollOps.linesReused.get(),
        TerminalScrollOps.cellsRead.get(),
    )

/**
 * Runs [action] (writes, resizes) and builds one snapshot of all of it, with none built meanwhile.
 */
fun TerminalEmulator.batchForTesting(action: TerminalEmulator.() -> Unit) {
    val terminal = this as TerminalEmulatorImpl
    // A scheduled snapshot run waits for the lock, so none is built until it's free.
    synchronized(terminal.damageLock) {
        action()
        terminal.processPendingUpdates()
    }
}

/**
 * Reads every screen row again into a new snapshot: libvterm's screen, to compare kept rows with.
 */
fun TerminalEmulator.rereadScreenForTesting() {
    val terminal = this as TerminalEmulatorImpl
    synchronized(terminal.damageLock) {
        val size = terminal.dimensions
        terminal.addDamageRegion(0, size.rows, 0, size.columns, preserveSegments = true)
        terminal.processPendingUpdates()
    }
}

/**
 * The latest snapshot's rows, the newest [scrollback] lines of history first: each row's text, its
 * cells' attributes, its segments (links among them), images and wrap, then the cursor and the
 * active screen.
 */
fun TerminalEmulator.screenForTesting(scrollback: Int = Int.MAX_VALUE): List<String> {
    val snapshot = (this as TerminalEmulatorImpl).snapshot.value
    return (snapshot.scrollback.takeLast(scrollback) + snapshot.lines).map { line ->
        val cells = line.cells
        "${line.row} ${line.text} | " +
            (0 until cells.size).joinToString(",") { col ->
                "${cells.width(col)}:${cells.flags(col)}:${cells.foreground(col).toArgb()}:${cells.background(col).toArgb()}"
            } +
            " ${line.semanticSegments} images=${line.images.size} wrapped=${line.softWrapped}"
    } +
        listOf(
            "cursor ${snapshot.cursorRow},${snapshot.cursorCol} ${snapshot.cursorVisible} alternate=${snapshot.alternateScreen}",
        )
}

/**
 * Each row (scrollback counted back from -1, then screen rows) with whether its cells survive being
 * written as records three records into a buffer and read back.
 */
fun TerminalEmulator.cellRecordRoundTripsForTesting(): List<Pair<Int, Boolean>> {
    val snapshot = (this as? TerminalEmulatorImpl)?.snapshot?.value ?: return emptyList()
    val buffer = CellData.buffer()
    val skip = 3 * CellData.BYTES
    val rows =
        snapshot.scrollback.withIndex().map { (index, line) ->
            index - snapshot.scrollback.size to line
        } + snapshot.lines.withIndex().map { (row, line) -> row to line }
    return rows.map { (row, line) ->
        val cells = line.cells
        val records = CellData.buffer()
        CellData.writeRange(
            records,
            0,
            cells.size,
            cells,
            androidx.compose.ui.graphics.Color.White,
            androidx.compose.ui.graphics.Color.Black,
        )
        for (byte in 0 until cells.size * CellData.BYTES) buffer.put(skip + byte, records.get(byte))
        row to
            (PackedCells.Builder(cells.size).apply { read(buffer, skip, cells.size) }.build() ==
                cells)
    }
}

/**
 * Each cell of [row] (scrollback counted back from -1) as `text width fg bg flags`, where the
 * colors and flags are in hex.
 */
fun TerminalEmulator.cellsForTesting(row: Int): List<String> {
    val snapshot = (this as? TerminalEmulatorImpl)?.snapshot?.value ?: return emptyList()
    val line =
        if (row < 0) snapshot.scrollback.getOrNull(snapshot.scrollback.size + row)
        else snapshot.lines.getOrNull(row)
    val cells = line?.cells ?: return emptyList()
    return (0 until cells.size).map { col ->
        "${cells.text(col, col + 1)} ${cells.width(col)} ${Integer.toHexString(cells.foreground(col).toArgb())} " +
            "${Integer.toHexString(cells.background(col).toArgb())} ${Integer.toHexString(cells.flags(col))}"
    }
}

/**
 * The GL renderer's CPU side (docs/rendering.md, "The GL desktop"): [tiles] [TerminalGlTile]s
 * sharing one atlas, fed rows of cells written as text, with glyphs from a stand-in rasteriser that
 * draws each glyph as a box of its cells, [pad] device pixels wider all round. Cells are one object
 * per id, so showing a row's id again at another row moves it, as a scroll does.
 */
class TerminalGlTileForTesting(
    private val cellWidth: Float = 10f,
    private val cellHeight: Float = 20f,
    /**
     * Device pixels per layout pixel, at which glyphs rasterise; a change lays every slot out
     * again.
     */
    var scale: Float = 1f,
    private val atlasSize: Int = 1024,
    private val pad: Int = 2,
    tiles: Int = 1,
    private val baseline: Float = 15f,
) {
    private val cellsById = HashMap<String, PackedCells>()
    private val tiles = List(tiles) { TerminalGlTile() }
    private val shown = MutableList(tiles) { emptyList<TerminalLine>() }
    private val columns = IntArray(tiles)

    /** Glyphs rasterised so far. */
    var rasterized = 0
        private set

    /** The quarter-pixel phase of each glyph rasterised so far, in order. */
    val phases = mutableListOf<Int>()

    /** Decorations rasterised so far. */
    var decorationsRasterized = 0
        private set

    /** Box-drawing and block characters rasterised so far. */
    var boxesRasterized = 0
        private set

    private val rasterizer =
        object : TerminalGlRasterizer {
            override fun rasterize(
                cells: PackedCells,
                col: Int,
                metrics: TerminalGlMetrics,
                phase: Int,
            ): TerminalGlRaster? {
                rasterized++
                phases += phase
                val char = cells.charAt(col)
                if (char == INKLESS) return null
                val width = (metrics.cellWidth * cells.width(col) * metrics.scale).toInt() + pad * 2
                val height = (metrics.cellHeight * metrics.scale).toInt() + pad * 2
                return TerminalGlRaster(
                    width,
                    height,
                    IntArray(width * height),
                    pad,
                    pad,
                    cells.singleCodePoint(col) >= 0x1F000,
                    baseline = pad + Math.round(metrics.baseline * metrics.scale),
                )
            }

            override fun decoration(
                kind: Int,
                columns: Int,
                metrics: TerminalGlMetrics,
            ): TerminalGlRaster {
                decorationsRasterized++
                val width = Math.round(metrics.cellWidth * columns * metrics.scale)
                val height = Math.round(metrics.cellHeight * metrics.scale)
                return TerminalGlRaster(
                    width,
                    height,
                    IntArray(width * height),
                    0,
                    0,
                    color = false,
                )
            }

            override fun box(
                ch: Char,
                columns: Int,
                dashes: Int,
                left: Int,
                top: Int,
                width: Int,
                height: Int,
                metrics: TerminalGlMetrics,
            ): TerminalGlRaster {
                boxesRasterized++
                return TerminalGlRaster(
                    width,
                    height,
                    IntArray(width * height),
                    0,
                    0,
                    color = false,
                )
            }
        }
    private var atlas = TerminalGlAtlas(atlasSize, rasterizer)

    /**
     * Cells for [id]: [clusters] one cell each (by default [text]'s characters), a cluster in
     * [wide] taking two columns, each cell with [foreground], [background] and [flags] (bold 1,
     * italic 8, reverse 32, [DEFAULT_BACKGROUND]). The same id gives the same cells, so the rest
     * count only the first time.
     */
    fun cells(
        id: String,
        text: String = id,
        foreground: Int = 0xFFFFFFFF.toInt(),
        background: Int = 0xFF000000.toInt(),
        flags: Int = DEFAULT_BACKGROUND,
        wide: Set<String> = emptySet(),
        clusters: List<String> = text.codePoints().toArray().map { String(Character.toChars(it)) },
    ): Any = cellsById.getOrPut(id) { testCells(clusters, foreground, background, flags, wide) }

    /** Whether plain-text URLs count as links, as the terminal's setting says. */
    var autoDetectUrls = false

    private val layouts = java.util.IdentityHashMap<PackedCells, ShapedLine>()

    /**
     * From the next frame, the cells of [id] lay out shaped with their logical columns at [visual]
     * (a new layout each call, as the shaping engine gives when a paragraph changes), or plainly
     * with null.
     */
    fun shape(id: String, visual: IntArray?) {
        val cells = cells(id) as PackedCells
        if (visual == null) {
            layouts.remove(cells)
            return
        }
        val logical =
            IntArray(visual.size).also { for (col in visual.indices) it[visual[col]] = col }
        layouts[cells] =
            ShapedLine(
                visual,
                logical,
                ByteArray(visual.size),
                IntArray(visual.size),
                arrayOfNulls(visual.size),
            )
    }

    /**
     * A frame in which only [tile] shows [rows] (from [cells]), [columns] wide, the rows in [links]
     * each one OSC 8 link.
     */
    fun show(
        rows: List<Any>,
        columns: Int = widest(rows),
        tile: Int = 0,
        links: Set<Int> = emptySet(),
    ) {
        set(tile, rows, columns, links)
        updateGlTiles(atlas, listOf(tiles[tile])) { update(tile) }
    }

    /** A frame in which tile `i` shows [frames]`[i]`, each as wide as its widest row. */
    fun showAll(vararg frames: List<Any>) {
        frames.forEachIndexed { tile, rows -> set(tile, rows, widest(rows)) }
        updateGlTiles(atlas, tiles.take(frames.size)) { update(tiles.indexOf(it)) }
    }

    /** Drops every glyph, as when the GL surface goes; the next frame builds again. */
    fun resetAtlas() = atlas.reset()

    /** A new, empty atlas in the old one's place. */
    fun replaceAtlas() {
        atlas = TerminalGlAtlas(atlasSize, rasterizer)
    }

    fun uploads(tile: Int = 0): Set<Int> = tiles[tile].uploads.stream().toArray().toSet()

    fun damagedRows(tile: Int = 0): Set<Int> = tiles[tile].damagedRows.stream().toArray().toSet()

    fun rebuilt(tile: Int = 0): Boolean = tiles[tile].rebuilt

    fun decorated(tile: Int = 0): Boolean = tiles[tile].decorated

    fun slotOfRow(tile: Int = 0): List<Int> = tiles[tile].let { t -> List(t.rows) { t.slotOf(it) } }

    fun rowOfSlot(tile: Int = 0): List<Int> = tiles[tile].rowOfSlot.toList()

    val atlasGeneration: Int
        get() = atlas.generation

    val atlasVerticalOverflow: Int
        get() = atlas.verticalOverflow

    /** Rasters waiting for the GL thread, as "x,y widthxheight"; taking them empties the queue. */
    fun takeAtlasUploads(): List<String> =
        atlas.pending
            .map { "${it.x},${it.y} ${it.raster.width}x${it.raster.height}" }
            .also { atlas.pending.clear() }

    /**
     * [row]'s background and glyph instances, [TerminalGlTile.FLOATS] floats per column, as drawn.
     */
    fun instances(row: Int, tile: Int = 0): Pair<FloatArray, FloatArray> {
        val t = tiles[tile]
        val size = t.columns * TerminalGlTile.FLOATS
        val start = t.slotOf(row) * size
        return t.backgrounds.copyOfRange(start, start + size) to
            t.glyphs.copyOfRange(start, start + size)
    }

    /**
     * Rows whose instances differ from a tile that builds every row afresh from the same atlas, or
     * (with no atlas glyph to compare) every row when the tile was built against another atlas.
     */
    fun rowsUnlikeAFreshBuild(tile: Int = 0): List<Int> {
        val t = tiles[tile]
        if (!t.builtAgainst(atlas)) return shown[tile].indices.toList()
        val fresh = TerminalGlTile()
        val generation = atlas.generation
        fresh.update(
            shown[tile],
            columns[tile],
            metrics(),
            atlas,
            autoDetectUrls,
            shaped = { layouts[shown[tile][it].cells] },
        )
        check(atlas.generation == generation) {
            "the fresh build needed glyphs the atlas had no room for"
        }
        val size = t.columns * TerminalGlTile.FLOATS
        return shown[tile].indices.filter { row ->
            val mine = t.slotOf(row) * size
            val theirs = fresh.slotOf(row) * size
            !t.backgrounds
                .copyOfRange(mine, mine + size)
                .contentEquals(fresh.backgrounds.copyOfRange(theirs, theirs + size)) ||
                !t.glyphs
                    .copyOfRange(mine, mine + size)
                    .contentEquals(fresh.glyphs.copyOfRange(theirs, theirs + size)) ||
                !t.decorations
                    .copyOfRange(mine, mine + size)
                    .contentEquals(fresh.decorations.copyOfRange(theirs, theirs + size))
        }
    }

    private fun widest(rows: List<Any>) = rows.maxOfOrNull { (it as PackedCells).size } ?: 0

    private fun set(tile: Int, rows: List<Any>, columns: Int, links: Set<Int> = emptySet()) {
        this.columns[tile] = columns
        shown[tile] = rows.mapIndexed { row, cells ->
            val packed = cells as PackedCells
            TerminalLine(
                row,
                packed,
                semanticSegments =
                    if (row in links)
                        listOf(
                            SemanticSegment(
                                0,
                                packed.size,
                                SemanticType.HYPERLINK,
                                "https://example.com/$row",
                            ),
                        )
                    else emptyList(),
            )
        }
    }

    private fun update(tile: Int) =
        tiles[tile].update(
            shown[tile],
            columns[tile],
            metrics(),
            atlas,
            autoDetectUrls,
            shaped = { layouts[shown[tile][it].cells] },
        )

    /** [row]'s decoration instances, [TerminalGlTile.FLOATS] floats per column, as drawn. */
    fun decorations(row: Int, tile: Int = 0): FloatArray {
        val t = tiles[tile]
        val size = t.columns * TerminalGlTile.FLOATS
        val start = t.slotOf(row) * size
        return t.decorations.copyOfRange(start, start + size)
    }

    private fun metrics() = TerminalGlMetrics(16f, cellWidth, cellHeight, baseline, scale)

    companion object {
        const val DEFAULT_BACKGROUND = CellData.DEFAULT_BACKGROUND
        const val FLOATS = TerminalGlTile.FLOATS

        /** A character the stand-in rasteriser draws no ink for. */
        const val INKLESS = '\u2800'
    }
}

/** The slot that draws [row]: the one the GPU draws at that row ([TerminalGlTile.rowOfSlot]). */
internal fun TerminalGlTile.slotOf(row: Int): Int = rowOfSlot.indexOf(row)

/** Cells built from [clusters] through cell records, as the native core delivers them. */
internal fun testCells(
    clusters: List<String>,
    foreground: Int,
    background: Int,
    flags: Int,
    wide: Set<String>,
): PackedCells {
    val columns = clusters.sumOf { if (it in wide) 2 else 1 }
    val records = CellData.buffer()
    var col = 0
    for (cluster in clusters) {
        val width = if (cluster in wide) 2 else 1
        val codePoints = cluster.codePoints().toArray()
        for (part in 0 until width) {
            val base = col++ * CellData.BYTES
            if (part == 0)
                codePoints.forEachIndexed { slot, cp -> records.putInt(base + slot * 4, cp) }
            records.putInt(base + CellData.WIDTH, if (part == 0) width else 0)
            records.putInt(base + CellData.FOREGROUND, foreground)
            records.putInt(base + CellData.BACKGROUND, background)
            records.putInt(base + CellData.FLAGS, flags)
        }
    }
    return PackedCells.Builder(columns).apply { read(records, 0, columns) }.build()
}

/**
 * The GL cursor over [text]'s cell at [col] (block 0, underline 1, bar 2), as termlib's
 * cursorBounds places it: (left, top, width, height) in a row of [cellWidth] by [cellHeight] cells.
 */
fun terminalGlCursorForTesting(
    text: String,
    col: Int,
    shape: Int,
    cellWidth: Float = 10f,
    cellHeight: Float = 20f,
    wide: Set<String> = emptySet(),
): List<Float> {
    val clusters = text.codePoints().toArray().map { String(Character.toChars(it)) }
    val line =
        TerminalLine(
            0,
            testCells(
                clusters,
                0xFFFFFFFF.toInt(),
                0xFF000000.toInt(),
                CellData.DEFAULT_BACKGROUND,
                wide,
            ),
        )
    val metrics = TerminalGlMetrics(16f, cellWidth, cellHeight, 15f, 1f)
    // A row that needs shaping lays out over its whole paragraph.
    val view =
        TerminalGlView(
            TerminalSnapshot.empty(1, line.cells.size).copy(lines = listOf(line)),
            0,
            listOf(line),
        )
    val shaped =
        TerminalGlShaper(TerminalTextPaint(android.graphics.Typeface.MONOSPACE, 16f))
            .layouts(view, cellWidth)(0)
    return terminalGlCursor(line, 0, col, CursorShape.entries[shape], metrics, shaped).take(4)
}

/** An opaque ARGB image, row by row. */
class TerminalGlImageForTesting(val width: Int, val height: Int, val pixels: IntArray) {
    fun at(x: Int, y: Int): Int = pixels[y * width + x]
}

/**
 * The GPU drawing [tile] (backgrounds, glyphs, decorations) with its grid's corner at ([originX],
 * [originY]) and [scale] surface pixels a layout pixel, within [clip].
 */
internal fun softwareTerminal(
    surface: IntArray,
    width: Int,
    height: Int,
    tile: TerminalGlTile,
    originX: Float,
    originY: Float,
    rowHeight: Float,
    scale: Float,
    texture: IntArray,
    textureSize: Int,
    clip: IntArray,
) {
    val instances = ArrayList<Pair<Int, Int>>()
    for (row in 0 until tile.rows) {
        val slot = tile.slotOf(row)
        for (col in 0 until tile.columns) {
            instances += (slot * tile.columns + col) * TerminalGlTile.FLOATS to row
        }
    }
    softwareQuads(
        surface,
        width,
        height,
        tile.backgrounds,
        instances,
        originX,
        originY,
        rowHeight,
        scale,
        solid = true,
        texture,
        textureSize,
        clip,
    )
    softwareQuads(
        surface,
        width,
        height,
        tile.glyphs,
        instances,
        originX,
        originY,
        rowHeight,
        scale,
        solid = false,
        texture,
        textureSize,
        clip,
    )
    softwareQuads(
        surface,
        width,
        height,
        tile.decorations,
        instances,
        originX,
        originY,
        rowHeight,
        scale,
        solid = false,
        texture,
        textureSize,
        clip,
    )
}

/**
 * Where an instance at [y], [height] high in row [row] ends, in layout pixels, as the vertex shader
 * ends it: one down its whole row ends to the bit where the next row starts, so rows meet without a
 * seam.
 */
internal fun TerminalGlSnap.bottom(y: Float, height: Float, row: Int, rowHeight: Float): Float =
    if (y == 0f && height == rowHeight) (row + 1f) * rowHeight else y + row * rowHeight + height

/**
 * The texel of a raster [texels] across that the pixel [offset] into a quad [span] across takes:
 * texel for pixel, the last repeating, while the two are within a pixel; else the texel under the
 * pixel's center, in whole numbers, as the fragment shader takes it.
 */
internal fun TerminalGlSnap.texel(offset: Int, span: Int, texels: Int): Int =
    minOf(
        if (abs(span - texels) <= 1) offset else (2 * offset + 1) * texels / (2 * span),
        texels - 1,
    )

/**
 * The GPU drawing [instances] of [data] (each its offset and row) into [surface], an opaque surface
 * [width] across, with the shader's arithmetic ([TerminalGlSnap]): at a terminal's corner
 * ([originX], [originY]) with rows [rowHeight] apart, [scale] surface pixels a layout pixel;
 * [solid] as backgrounds draw, else sampling [texture] ([textureSize] across) and blending
 * premultiplied color over what is there (ONE, ONE_MINUS_SRC_ALPHA); only within [clip] (x, y,
 * width, height), as the scissor cuts.
 */
internal fun softwareQuads(
    surface: IntArray,
    width: Int,
    height: Int,
    data: FloatArray,
    instances: List<Pair<Int, Int>>,
    originX: Float,
    originY: Float,
    rowHeight: Float,
    scale: Float,
    solid: Boolean,
    texture: IntArray,
    textureSize: Int,
    clip: IntArray,
) {
    val left = maxOf(clip[0], 0)
    val top = maxOf(clip[1], 0)
    val right = minOf(clip[0] + clip[2], width)
    val bottom = minOf(clip[1] + clip[3], height)
    for ((at, row) in instances) {
        if (data[at + 2] == 0f) continue
        val x0 = TerminalGlSnap.edge(originX, data[at], scale)
        val y0 = TerminalGlSnap.edge(originY, data[at + 1] + row * rowHeight, scale)
        val x1 = TerminalGlSnap.edge(originX, data[at] + data[at + 2], scale)
        val y1 =
            TerminalGlSnap.edge(
                originY,
                TerminalGlSnap.bottom(data[at + 1], data[at + 3], row, rowHeight),
                scale,
            )
        val u = data[at + 4].toInt()
        val v = data[at + 5].toInt()
        val texelsX = data[at + 6].toInt() - u
        val texelsY = data[at + 7].toInt() - v
        val own = data[at + 11] < 0f
        for (y in maxOf(y0, top) until minOf(y1, bottom)) for (x in
            maxOf(x0, left) until minOf(x1, right)) {
            val texel =
                if (solid) -1
                else
                    texture[
                        (v + TerminalGlSnap.texel(y - y0, y1 - y0, texelsY)) * textureSize +
                            u +
                            TerminalGlSnap.texel(x - x0, x1 - x0, texelsX)]
            val coverage = texel ushr 24
            // Premultiplied source: a tinted coverage, or the texel's own colors.
            val sourceAlpha =
                if (own) coverage else if (solid) 255 else Math.round(data[at + 11] * coverage)
            fun channel(index: Int, shift: Int): Int {
                val source =
                    if (own) (texel ushr shift) and 0xFF
                    else Math.round(data[at + index] * coverage)
                val under =
                    if (solid) 0
                    else ((surface[y * width + x] ushr shift) and 0xFF) * (255 - sourceAlpha) / 255
                return minOf(255, source + under)
            }
            surface[y * width + x] =
                (0xFF shl 24) or (channel(8, 16) shl 16) or (channel(9, 8) shl 8) or channel(10, 0)
        }
    }
}

/** A chrome image of [pixels] (premultiplied ARGB, white by default), told apart by [key]. */
fun terminalGlImageForTesting(
    key: Any,
    width: Int,
    height: Int,
    pixels: IntArray = IntArray(width * height) { -1 },
): TerminalGlImage = TerminalGlImage(key, width, height, pixels)

/**
 * What changed between two chromes ([TerminalGlChromeFrame.damage]): rects (x, y, width, height),
 * or null for everything.
 */
fun terminalGlChromeDamageForTesting(
    before: TerminalGlChrome?,
    after: TerminalGlChrome,
): List<List<Int>>? = TerminalGlChromeFrame.damage(before, after)?.map { it.toList() }

/**
 * Chrome as a GL frame takes it ([TerminalGlChromeFrame]), its images packed in an atlas
 * [atlasSize] square.
 */
class TerminalGlChromeForTesting(atlasSize: Int = 1024) {
    private val atlas = TerminalGlImageAtlas(atlasSize, atlasSize)
    private var frame: TerminalGlChromeFrame? = null

    /** The next frame's chrome. */
    fun frame(chrome: TerminalGlChrome) {
        frame = TerminalGlChromeFrame(chrome, atlas)
    }

    /** Its instances, as the shader reads them. */
    val instances: List<List<Float>>
        get() = frame!!.instances.toList().chunked(TerminalGlTile.FLOATS)

    /** Each layer's (under start, over start, over end) among [instances], lowest layer first. */
    val ranges: List<List<Int>>
        get() =
            frame!!.let { f ->
                f.layers.indices.map { listOf(f.underStart[it], f.overStart[it], f.overEnd[it]) }
            }

    val occluders: List<TerminalGlOccluder>
        get() = frame!!.occluders

    val generation: Int
        get() = atlas.generation

    /** The images uploaded since the last call, as (x, y, width, height). */
    fun takeUploads(): List<List<Int>> =
        atlas.pending.map { listOf(it.x, it.y, it.width, it.height) }.also { atlas.pending.clear() }

    /**
     * How a frame draws [region] on [background] with terminals at [placements] under this chrome
     * ([TerminalGlFramePlan]), all as [preview] puts them: `clear x,y,w,h color`, `chrome start-end
     * x,y,w,h`, `terminal i x,y,w,h`.
     */
    fun steps(
        region: List<IntArray>,
        background: Int,
        placements: List<TerminalGlPlacement>,
        preview: TerminalGlPreview = TerminalGlPreview.NONE,
    ): List<String> =
        TerminalGlFramePlan.steps(
                region,
                background,
                frame,
                placements.map(preview::placement),
                frame?.occluders.orEmpty().map(preview::occluder),
                preview,
            )
            .map { step ->
                val r = step.rect.joinToString(",")
                when (step) {
                    is TerminalGlDrawStep.Clear -> "clear $r ${Integer.toHexString(step.color)}"
                    is TerminalGlDrawStep.Chrome -> "chrome ${step.start}-${step.end} $r"
                    is TerminalGlDrawStep.Terminal -> "terminal ${step.slot} $r"
                }
            }
}

/**
 * A terminal for [terminalGlDesktopImageForTesting]: [rows] of white text in cells [cellWidth] by
 * [cellHeight] at [fontPixels] with its [baseline], its grid's corner at ([x], [y]), drawn within
 * [clip] (left, top, right, bottom) in [layer] on [background]; with a block [cursor] at (row,
 * column), over a pending [deadKey] (a code point, or 0) there.
 */
class TerminalGlDesktopTerminalForTesting(
    val rows: List<String>,
    val x: Int,
    val y: Int,
    val clip: IntArray,
    val layer: Float,
    val background: Int = 0xFF000000.toInt(),
    val cellWidth: Float = 10f,
    val cellHeight: Float = 20f,
    val fontPixels: Float = 16f,
    val baseline: Float = cellHeight * 0.8f,
    val cursor: Pair<Int, Int>? = null,
    val deadKey: Int = 0,
)

/**
 * A desktop [width] by [height] as a GL frame draws it whole ([TerminalGlFramePlan]): [chrome] and
 * [terminals], through the chrome's instances and images, each terminal's tile and the glyph atlas,
 * and the shader's arithmetic, all where [preview] puts them.
 */
fun terminalGlDesktopImageForTesting(
    width: Int,
    height: Int,
    chrome: TerminalGlChrome,
    terminals: List<TerminalGlDesktopTerminalForTesting>,
    preview: TerminalGlPreview = TerminalGlPreview.NONE,
): TerminalGlImageForTesting {
    val chromeSize = 1024
    val images = TerminalGlImageAtlas(chromeSize, chromeSize)
    val frame = TerminalGlChromeFrame(chrome, images)
    val chromeTexture = IntArray(chromeSize * chromeSize)
    for (upload in images.pending) for (y in 0 until upload.height) for (x in
        0 until upload.width) {
        chromeTexture[(upload.y + y) * chromeSize + upload.x + x] =
            upload.pixels[y * upload.width + x]
    }
    val atlasSize = 2048
    val atlas =
        TerminalGlAtlas(atlasSize, TerminalGlPaintRasterizer(android.graphics.Typeface.MONOSPACE))
    val tiles = terminals.map { TerminalGlTile() }
    val lines = terminals.map { t ->
        t.rows.mapIndexed { row, text ->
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
    }
    val metrics = terminals.map {
        TerminalGlMetrics(it.fontPixels, it.cellWidth, it.cellHeight, it.baseline, 1f)
    }
    updateGlTiles(atlas, tiles) { tile ->
        val i = tiles.indexOf(tile)
        val dead =
            terminals[i]
                .cursor
                ?.takeIf { terminals[i].deadKey != 0 }
                ?.let { TerminalGlDeadKey(it.first, it.second, terminals[i].deadKey) }
        tile.update(
            lines[i],
            lines[i].maxOfOrNull { it.cells.size } ?: 1,
            metrics[i],
            atlas,
            deadKey = dead,
        )
    }
    val texture = IntArray(atlasSize * atlasSize)
    for (upload in atlas.pending) for (y in 0 until upload.raster.height) for (x in
        0 until upload.raster.width) {
        texture[(upload.y + y) * atlasSize + upload.x + x] =
            upload.raster.pixels[y * upload.raster.width + x]
    }
    val placements = terminals.map {
        preview.placement(
            TerminalGlPlacement(
                it.x.toFloat(),
                it.y.toFloat(),
                1f,
                it.cellHeight,
                it.clip[0],
                it.clip[1],
                it.clip[2],
                it.clip[3],
                it.layer,
                it.background,
            ),
        )
    }
    val surface = IntArray(width * height)
    val chromeInstances =
        (0 until frame.instances.size / TerminalGlTile.FLOATS).map {
            it * TerminalGlTile.FLOATS to 0
        }
    for (step in
        TerminalGlFramePlan.steps(
            listOf(intArrayOf(0, 0, width, height)),
            chrome.background,
            frame,
            placements,
            frame.occluders.map(preview::occluder),
            preview,
        )) {
        when (step) {
            is TerminalGlDrawStep.Clear -> {
                val r = step.rect
                for (y in maxOf(r[1], 0) until minOf(r[1] + r[3], height)) for (x in
                    maxOf(r[0], 0) until minOf(r[0] + r[2], width)) {
                    surface[y * width + x] = step.color or (0xFF shl 24)
                }
            }
            is TerminalGlDrawStep.Chrome ->
                softwareQuads(
                    surface,
                    width,
                    height,
                    frame.instances,
                    chromeInstances.subList(step.start, step.end),
                    preview.x,
                    preview.y,
                    0f,
                    preview.scale,
                    solid = false,
                    chromeTexture,
                    chromeSize,
                    step.rect,
                )
            is TerminalGlDrawStep.Terminal -> {
                val p = placements[step.slot]
                val tile = tiles[step.slot]
                softwareTerminal(
                    surface,
                    width,
                    height,
                    tile,
                    p.originX,
                    p.originY,
                    p.rowHeight,
                    p.scale,
                    texture,
                    atlasSize,
                    step.rect,
                )
                // The cursor: a pending dead key's glyph, then the block inverting its cell's color
                // (ONE_MINUS_DST_COLOR).
                terminals[step.slot].cursor?.let { (row, col) ->
                    tile.deadKey?.let {
                        softwareQuads(
                            surface,
                            width,
                            height,
                            it,
                            listOf(0 to it[TerminalGlTile.FLOATS].toInt()),
                            p.originX,
                            p.originY,
                            p.rowHeight,
                            p.scale,
                            solid = false,
                            texture,
                            atlasSize,
                            step.rect,
                        )
                    }
                    val quad =
                        terminalGlCursor(
                            lines[step.slot][row],
                            row,
                            col,
                            CursorShape.BLOCK,
                            metrics[step.slot],
                        )
                    val r = step.rect
                    val x0 = TerminalGlSnap.edge(p.originX, quad[0], p.scale)
                    val x1 = TerminalGlSnap.edge(p.originX, quad[0] + quad[2], p.scale)
                    val y0 = TerminalGlSnap.edge(p.originY, quad[1] + row * p.rowHeight, p.scale)
                    val y1 =
                        TerminalGlSnap.edge(
                            p.originY,
                            TerminalGlSnap.bottom(quad[1], quad[3], row, p.rowHeight),
                            p.scale,
                        )
                    for (y in maxOf(y0, r[1], 0) until minOf(y1, r[1] + r[3], height)) for (x in
                        maxOf(x0, r[0], 0) until minOf(x1, r[0] + r[2], width)) {
                        surface[y * width + x] = surface[y * width + x] xor 0xFFFFFF
                    }
                }
            }
        }
    }
    return TerminalGlImageForTesting(width, height, surface)
}

/** Each terminal a desktop draws, as (layer, left, top, right, bottom). */
fun TerminalGlDesktopView.placementsForTesting(): List<List<Float>> =
    rendererForTesting.slotPlacementsForTesting().map {
        listOf(
            it.layer,
            it.left.toFloat(),
            it.top.toFloat(),
            it.right.toFloat(),
            it.bottom.toFloat(),
        )
    }

/** Whether a move in [this] terminal's history asks its desktop for a frame. */
fun TerminalGlDesktopTerminal.historyWatchedForTesting(): Boolean = historyWatched

/** The chrome a desktop's next frame draws. */
fun TerminalGlDesktopView.chromeForTesting(): TerminalGlChrome =
    rendererForTesting.chromeForTesting()

/** How often a desktop asked the soft keyboard to show. */
fun TerminalGlDesktopView.softKeyboardShowsForTesting(): Int = showRequestsForTesting

/** How many key handlers a desktop made (one per emulator taking keys). */
fun TerminalGlDesktopView.keyHandlersForTesting(): Int = keyHandlersForTesting

/**
 * The command, after any prompt, that a desktop's watch of the line before its cursor last took
 * (with Keyboard suggestions).
 */
fun TerminalGlDesktopView.watchedLineForTesting(): String? = watchedLineForTesting

/**
 * Whether its editor is the full one (Keyboard suggestions, for a program editing text), not the
 * plain-keys one.
 */
fun TerminalGlDesktopView.fullEditorForTesting(): Boolean = fullEditorForTesting

/** Each of its terminals' pending dead key (0 for none), in the order they were added. */
fun TerminalGlDesktopView.deadKeysForTesting(): List<Int> =
    rendererForTesting.slotDeadKeysForTesting()

/** The preview a desktop's next frame draws. */
fun TerminalGlDesktopView.previewForTesting(): TerminalGlPreview =
    rendererForTesting.previewForTesting()

/**
 * The rows that [emulator]'s terminals on a desktop show, one a line: the snapshot its GL thread
 * last took, which a selection starts from and a tap finds a link in, not the emulator's latest.
 * [emulator] has a terminal on the desktop.
 */
fun TerminalGlDesktopView.shownTextForTesting(emulator: TerminalEmulator): String =
    history(emulator as TerminalEmulatorImpl).let { history ->
        val (snapshot, position) = history.showing()
        history.rows(snapshot, position).joinToString("\n") { it.text.trimEnd('\u0000', ' ') }
    }

/** The surface a desktop draws on, while it has one. */
fun TerminalGlDesktopView.surfaceViewForTesting(): android.view.SurfaceView? =
    (0 until childCount)
        .map(::getChildAt)
        .filterIsInstance<android.view.SurfaceView>()
        .firstOrNull()

/**
 * A GL terminal's history over [terminal] ([TerminalGlHistory]), as the GL thread keeps it, beside
 * termlib's own [TerminalScreenState] fed the same snapshots and moves. [update] takes the
 * terminal's latest snapshot. [rows] are the rows the GL terminal draws, trimmed, and [composeRows]
 * the screen state's. [cells] are the drawn rows' cells objects, and [moves] counts the frames
 * asked for.
 */
class TerminalGlHistoryForTesting internal constructor(private val terminal: TerminalEmulatorImpl) {
    var moves = 0
        private set

    private val history =
        TerminalGlHistory(terminal.snapshot.value).also { it.onMoved = { moves++ } }
    private val screen = TerminalScreenState(terminal.snapshot.value)
    val controller: ScrollController
        get() = history.controller

    fun update() {
        history.update(terminal.snapshot.value)
        screen.updateSnapshot(terminal.snapshot.value)
    }

    /**
     * Moves both views: a [lines] scroll, or to the top ([Int.MAX_VALUE]) or the bottom
     * ([Int.MIN_VALUE]).
     */
    fun scroll(lines: Int) {
        when (lines) {
            Int.MAX_VALUE -> {
                controller.scrollToTop()
                screen.scrollToTop()
            }
            Int.MIN_VALUE -> {
                controller.scrollToBottom()
                screen.scrollToBottom()
            }
            else -> {
                controller.scrollBy(lines)
                screen.scrollBy(lines)
            }
        }
    }

    fun rows(): List<String> = history.view().lines.map { it.text.trimEnd('\u0000', ' ') }

    fun composeRows(): List<String> =
        List(screen.snapshot.rows) { screen.getVisibleLine(it).text.trimEnd('\u0000', ' ') }

    val composePosition: Int
        get() = screen.scrollbackPosition

    fun cells(): List<Any> = history.view().lines.map { it.cells }

    /**
     * Whether the GL cursor hides, as it does back in history (the drawn rows'), and its blink
     * stops (the view's).
     */
    val cursorHidden: Pair<Boolean, Boolean>
        get() {
            history.view()
            return (history.scrolledBack != 0) to !history.live
        }
}

fun TerminalEmulator.glHistoryForTesting(): TerminalGlHistoryForTesting =
    TerminalGlHistoryForTesting(this as TerminalEmulatorImpl)

/**
 * The GL terminal's shaper ([TerminalGlShaper]) over rows given as text, one cells object per text
 * (so text shown again keeps its cells, as an unchanged line does): each [frame] shapes [screen]
 * below [history], [position] lines back, and gives each drawn row's visual columns, or null for a
 * row laid out plainly; [layouts] holds that frame's layouts, and [globalWrites] counts Compose
 * state written outside snapshots while shaping.
 */
class TerminalGlShaperForTesting(private val cellWidth: Float = 10f) {
    private val cells = HashMap<String, PackedCells>()
    private val shaper =
        TerminalGlShaper(
            TerminalTextPaint(android.graphics.Typeface.MONOSPACE, 16f).apply {
                isLinearText = true
                isSubpixelText = true
            },
        )
    var globalWrites = 0
        private set

    private var frames = 0L
    var layouts: List<Any?> = emptyList()
        private set

    /** [wrapped]: the screen rows that end in a soft wrap, so a paragraph continues on the next. */
    fun frame(
        history: List<String>,
        screen: List<String>,
        position: Int = 0,
        wrapped: Set<Int> = emptySet(),
    ): List<List<Int>?> {
        fun line(text: String, row: Int) =
            TerminalLine(
                row,
                cells.getOrPut(text) {
                    testCells(
                        text.codePoints().toArray().map { String(Character.toChars(it)) },
                        0xFFFFFFFF.toInt(),
                        0xFF000000.toInt(),
                        CellData.DEFAULT_BACKGROUND,
                        emptySet(),
                    )
                },
            )
        val columns = (history + screen).maxOf { it.codePointCount(0, it.length) }
        // Each frame a new snapshot, as the terminal publishes: the shaping engine starts afresh on
        // one.
        val snapshot =
            TerminalSnapshot.empty(screen.size, columns)
                .copy(
                    lines =
                        screen.mapIndexed { row, text ->
                            line(text, row).copy(softWrapped = row in wrapped)
                        },
                    scrollback = history.mapIndexed { row, text -> line(text, row) },
                    sequenceNumber = ++frames,
                )
        val view = TerminalGlHistory(snapshot).also { it.controller.scrollBy(position) }.view()
        val observer =
            androidx.compose.runtime.snapshots.Snapshot.registerGlobalWriteObserver {
                globalWrites++
            }
        try {
            val shaped = shaper.layouts(view, cellWidth)
            layouts = view.lines.indices.map(shaped)
        } finally {
            observer.dispose()
        }
        return layouts.mapIndexed { row, layout ->
            (layout as ShapedLine?)?.let { shaped ->
                (0 until view.lines[row].cells.size).map(shaped::visualColumn)
            }
        }
    }
}

/** The rate the desktop's surface last asked of the display (API 35+), if any. */
val TerminalGlDesktopView.votedRateForTesting: Float?
    get() = rendererForTesting.votedForTesting

/** Actual ICU segmentation and render shaping over explicit terminal graphemes. */
fun cursorContextForTesting(
    rows: List<List<String>>,
    row: Int,
    column: Int,
    wrapped: Set<Int> = emptySet(),
    wide: Set<String> = emptySet(),
    locale: java.util.Locale = java.util.Locale.ROOT,
): TerminalCursorContext {
    val lines = rows.mapIndexed { index, cells ->
        TerminalLine(
            index,
            testCells(cells, -1, 0xFF000000.toInt(), CellData.DEFAULT_BACKGROUND, wide),
            softWrapped = index in wrapped,
        )
    }
    val snapshot =
        TerminalSnapshot.empty(rows.size, lines.maxOf { it.cells.size })
            .copy(
                lines = lines,
                cursorRow = row,
                cursorCol = column,
            )
    val paint = TerminalTextPaint(android.graphics.Typeface.MONOSPACE, 16f)
    val state = TerminalScreenState(snapshot)
    return TerminalCursorWords().read(snapshot, locale) { paint.layoutIfShaped(state, it, 10f) }!!
}

/**
 * The production IME context extraction over explicit screen cells, without an Android input
 * method.
 */
fun imeContextForTesting(
    rows: List<List<String>>,
    row: Int,
    column: Int,
    wrapped: Set<Int> = emptySet(),
    wide: Set<String> = emptySet(),
    commandStart: Pair<Int, Int>? = null,
): Pair<String, String> {
    val lines = rows.mapIndexed { index, cells ->
        TerminalLine(
            index,
            testCells(cells, -1, 0xFF000000.toInt(), CellData.DEFAULT_BACKGROUND, wide),
            softWrapped = index in wrapped,
            semanticSegments =
                if (commandStart?.first == index)
                    listOf(
                        SemanticSegment(
                            commandStart.second,
                            commandStart.second,
                            SemanticType.COMMAND_INPUT,
                        ),
                    )
                else emptyList(),
        )
    }
    val snapshot =
        TerminalSnapshot.empty(rows.size, lines.maxOf { it.cells.size })
            .copy(
                lines = lines,
                cursorRow = row,
                cursorCol = column,
            )
    val text = snapshot.beforeCursor()
    return text to snapshot.inputBeforeCursor(text)
}
