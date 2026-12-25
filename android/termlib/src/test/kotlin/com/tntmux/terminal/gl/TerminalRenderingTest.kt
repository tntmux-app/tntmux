package com.tntmux.terminal.gl

import com.tntmux.terminal.termlib.TerminalGlShaperForTesting
import com.tntmux.terminal.termlib.batchForTesting
import com.tntmux.terminal.termlib.cellRecordRoundTripsForTesting
import com.tntmux.terminal.termlib.cursorForTesting
import com.tntmux.terminal.termlib.glHistoryForTesting
import com.tntmux.terminal.termlib.rereadScreenForTesting
import com.tntmux.terminal.termlib.screenForTesting
import com.tntmux.terminal.termlib.setTerminalScrollOpsForTesting
import com.tntmux.terminal.termlib.terminalGlCursorForTesting
import com.tntmux.terminal.termlib.terminalScrollOpCountsForTesting
import com.tntmux.terminal.termlib.terminalSnapshotIntervalNanos
import org.connectbot.terminal.SelectionMode
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * termlib's renderer and emulator on Robolectric: the GL rasters against the Canvas reference, the
 * history, cursors, and scrolls.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class TerminalRenderingTest {

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun glAtlasGlyphsAreTheCanvasRenderersCellsPixelForPixel() {
        // Plain, bold, and italic text, a descender, a wide cell, a combining sequence, and a
        // fallback symbol: each raster placed at its origin is the Canvas pass's cell. (Box cells:
        // `glBoxDrawing*`.)
        for ((cluster, flags, wide) in
            listOf(
                Triple("a", 0, false),
                Triple("M", 0, false),
                Triple("g", 1, false),
                Triple("y", 8, false),
                Triple("\u4e2d", 0, true),
                Triple("e\u0301", 0, false),
                Triple("\u283f", 0, false),
                Triple("Q", 9, false),
            )) {
            val (differing, color) = terminalGlRasterMismatchesForTesting(cluster, flags, wide)
            assertEquals("$cluster with flags $flags", 0, differing)
            assertFalse("$cluster is white coverage, tinted on the GPU", color)
        }
        assertEquals(
            "a space has no ink, so no raster, as the Canvas pass draws nothing",
            0,
            terminalGlRasterMismatchesForTesting(" ").first,
        )
        // A terminal without a fixed size measures its cells from the paint and draws non-linear
        // text.
        for ((cluster, flags) in listOf("a" to 0, "g" to 1, "y" to 8)) {
            assertEquals(
                "$cluster with flags $flags, non-linear",
                0,
                terminalGlRasterMismatchesForTesting(
                        cluster,
                        flags,
                        fontPixels = 29f,
                        linear = false,
                    )
                    .first,
            )
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun glBoxDrawingJoinsItsNeighboursAsTheCanvasRendererDrawsIt() {
        // Light, heavy, and double lines, dashes joining their neighbours across and down, round
        // corners, diagonals, shading, and blocks: on whole-pixel cells the GL drawing is
        // `drawLine`'s. Cells drawn as rects match exactly; anti-aliased strokes (round corners,
        // diagonals), which are drawn over nothing and then blended rather than drawn over black,
        // carry the same ink within a few percent.
        val rows =
            listOf(
                "\u250c\u2500\u252c\u2500\u2510\u2554\u2550\u2566\u2550\u2557\u256d\u2500\u256e\u250f\u2501\u2513",
                "\u2502 \u2506 \u2502\u2551 \u2551 \u2551\u2502 \u2502\u2503\u254f\u2503",
                "\u251c\u2504\u253c\u2508\u2524\u2560\u2550\u256c\u2550\u2563\u2570\u2500\u256f\u2523\u254d\u252b",
                "\u2502\u254e\u2503\u2507\u2502\u2591\u2592\u2593\u2588\u2580\u2584\u258c\u2590 \u2573 ",
                "\u2514\u2500\u2534\u254c\u2518\u255a\u2550\u2569\u2550\u255d\u2596\u2597\u2598\u259d\u2571\u2572",
            )
        val stroked = setOf('\u256d', '\u256e', '\u256f', '\u2570', '\u2571', '\u2572', '\u2573')
        for ((cellWidth, cellHeight, font) in
            listOf(Triple(10f, 20f, 16f), Triple(14f, 27f, 24f))) {
            val (gl, canvas) = terminalGlImagesForTesting(rows, cellWidth, cellHeight, font)
            for ((row, text) in rows.withIndex()) for ((col, ch) in text.withIndex()) {
                val pixels =
                    (row * cellHeight.toInt() until (row + 1) * cellHeight.toInt()).flatMap { y ->
                        (col * cellWidth.toInt() until (col + 1) * cellWidth.toInt()).map { x ->
                            gl.at(x, y) and 0xFF to (canvas.at(x, y) and 0xFF)
                        }
                    }
                if (ch in stroked) {
                    val (inked, drawn) = pixels.sumOf { it.first } to pixels.sumOf { it.second }
                    assertTrue(
                        "$cellWidth x $cellHeight, $ch: ink $inked against $drawn",
                        kotlin.math.abs(inked - drawn) <= drawn / 20,
                    )
                    assertTrue(
                        "$cellWidth x $cellHeight, $ch: no pixel far off",
                        pixels.all { kotlin.math.abs(it.first - it.second) <= 64 },
                    )
                } else {
                    assertEquals(
                        "$cellWidth x $cellHeight, $ch at $col, $row: pixels unlike drawLine's",
                        0,
                        pixels.count { it.first != it.second },
                    )
                }
            }
        }
        // Fractional cells at a fractional corner: a line, a column of lines, and a block of
        // blocks still join, every pixel along them inked, the blocks solid.
        val (gl, _) =
            terminalGlImagesForTesting(
                listOf(
                    "\u2500".repeat(8),
                    "\u2502\u2588\u2588\u2588",
                    "\u2502\u2588\u2588\u2588",
                    "\u2502",
                ),
                9.6f,
                19.4f,
                originX = .3f,
                originY = .7f,
            )
        // The GPU snaps the terminal's corner and each edge in it to whole pixels apart.
        fun edge(origin: Float, local: Float) =
            kotlin.math.floor(origin + .5f).toInt() + kotlin.math.floor(local + .5f).toInt()
        fun inked(x: Int, y: Int) = gl.at(x, y) and 0xFFFFFF != 0
        for (x in edge(.3f, 0f) until edge(.3f, 8 * 9.6f)) {
            assertTrue(
                "the line has ink at x $x",
                (edge(.7f, 0f) until edge(.7f, 19.4f)).any { inked(x, it) },
            )
        }
        for (y in edge(.7f, 19.4f) until edge(.7f, 4 * 19.4f)) {
            assertTrue(
                "the column has ink at y $y",
                (edge(.3f, 0f) until edge(.3f, 9.6f)).any { inked(it, y) },
            )
        }
        for (y in edge(.7f, 19.4f) until edge(.7f, 3 * 19.4f)) for (x in
            edge(.3f, 9.6f) until edge(.3f, 4 * 9.6f)) {
            assertEquals("the blocks are solid at $x, $y", 0xFFFFFFFF.toInt(), gl.at(x, y))
        }
        // A cell a pixel smaller than another of the same size still shows its edge: right and
        // lower
        // eighths (one pixel at this size) keep their ink in every cell, whatever its rounding.
        val (eighths, _) =
            terminalGlImagesForTesting(
                listOf("\u2595".repeat(8), "\u2581".repeat(8)),
                9.6f,
                19.6f,
                originX = .3f,
                originY = .7f,
            )
        for ((row, name) in listOf(0 to "right", 1 to "lower")) for (col in 0 until 8) {
            val inked =
                (edge(.7f, row * 19.6f) until edge(.7f, (row + 1) * 19.6f)).any { y ->
                    (edge(.3f, col * 9.6f) until edge(.3f, (col + 1) * 9.6f)).any { x ->
                        eighths.at(x, y) and 0xFFFFFF != 0
                    }
                }
            assertTrue("the $name eighth in column $col has ink", inked)
        }
        // Shading keeps its pattern, anchored to the terminal, across cells of either rounding:
        // light
        // shade dots every other pixel both ways, medium shade a checkerboard.
        val (shade, _) =
            terminalGlImagesForTesting(
                listOf("\u2591".repeat(8), "\u2592".repeat(8)),
                9.6f,
                19.6f,
                originX = .3f,
                originY = .7f,
            )
        val left = edge(.3f, 0f)
        val top = edge(.7f, 0f)
        for (y in top until edge(.7f, 2 * 19.6f)) for (x in left until edge(.3f, 8 * 9.6f)) {
            val (tx, ty) = x - left to y - top
            val dot = if (y < edge(.7f, 19.6f)) tx % 2 == 0 && ty % 2 == 0 else (tx + ty) % 2 == 0
            assertEquals("shading at $x, $y", dot, shade.at(x, y) and 0xFFFFFF != 0)
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun glShapedRowsLieWhereTheCanvasRendererDrawsThem() {
        // Right-to-left and joined scripts, mixed with left-to-right text and mirrored brackets:
        // each cell's
        // cluster at its visual column, drawn as drawLine draws it, within a few levels of
        // anti-aliasing.
        val rows =
            listOf(
                "ab \u05e9\u05dc\u05d5\u05dd xy",
                "\u0645\u0631\u062d\u0628\u0627 ok",
                "\u05e9\u05dc\u05d5\u05dd (\u05e2\u05d5\u05dc\u05dd)",
            )
        val (gl, canvas) = terminalGlImagesForTesting(rows, 10f, 20f, 16f)
        var inked = 0
        var off = 0
        for (y in 0 until canvas.height) for (x in 0 until canvas.width) {
            val a = gl.at(x, y) and 0xFF
            val b = canvas.at(x, y) and 0xFF
            if (b > 0) inked++
            if (kotlin.math.abs(a - b) > 4) off++
        }
        assertTrue("the rows have ink", inked > 300)
        assertEquals("pixels more than 4 levels from drawLine's, of $inked inked", 0, off)
        // At a fractional cell width each cluster falls between pixels as in the Canvas pass, and
        // hangs
        // from the row's baseline as the plain glyphs do, so joined script runs on across cells:
        // pixel
        // for pixel drawLine's.
        val joined =
            listOf("\u0645\u0631\u062d\u0628\u0627\u0628\u0627\u0644\u0639\u0627\u0644\u0645")
        for ((cellWidth, cellHeight) in listOf(9.4f to 20f, 10.6f to 20f, 9.6f to 19.4f)) {
            val (fractional, reference) =
                terminalGlImagesForTesting(joined, cellWidth, cellHeight, 16f)
            var joinedInk = 0
            var unlike = 0
            for (y in 0 until reference.height) for (x in 0 until reference.width) {
                if (reference.at(x, y) and 0xFF > 0) joinedInk++
                if (fractional.at(x, y) and 0xFFFFFF != reference.at(x, y) and 0xFFFFFF) unlike++
            }
            assertTrue("$cellWidth x $cellHeight: the word has ink", joinedInk > 200)
            assertEquals(
                "$cellWidth x $cellHeight: pixels unlike drawLine's, of $joinedInk inked",
                0,
                unlike,
            )
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun glPlainTextLiesPixelForPixelWhereTheCanvasRendererDrawsItAtFractionalCells() {
        // Skia places linear text a quarter pixel at a time across, and rounds each row's baseline
        // to a
        // pixel: the GL glyphs rasterise at their cell's quarter and hang from that baseline, so at
        // any
        // fraction of a pixel every pixel matches drawLine's (the GL glyphs' fidelity gate).
        val rows =
            listOf(
                "The quick brown fox jumps over",
                "the lazy dog 0123456789 ~!@#$%",
                "iIl1|.,;:'\"`^ mMwW@&{}[]()<>",
            )
        // Without a fixed size, text is neither linear nor sub-pixel: Skia rounds each cell to a
        // whole pixel.
        // Zoomed, every row's baseline can fall on a half pixel (15 × 1.5): each glyph of a row
        // rounds alike.
        class Case(
            val cellWidth: Float,
            val cellHeight: Float,
            val linear: Boolean = true,
            val scale: Float = 1f,
            val baseline: Float? = null,
        ) {
            override fun toString() =
                "$cellWidth x $cellHeight${if (linear) "" else ", not linear"}${if (scale != 1f) " at $scale×" else ""}"
        }
        for (case in
            listOf(
                Case(9.4f, 20f),
                Case(9.75f, 19.5f),
                Case(10.6f, 19.4f),
                Case(10f, 20f),
                Case(9.6f, 18.7f),
                Case(9.4f, 19.4f, linear = false),
                Case(10f, 20f, linear = false, scale = 1.5f, baseline = 15f),
                Case(10f, 20f, scale = 1.5f, baseline = 15f),
                Case(9.4f, 19.4f, scale = 1.25f),
            )) {
            val (gl, canvas) =
                terminalGlImagesForTesting(
                    rows,
                    case.cellWidth,
                    case.cellHeight,
                    16f,
                    linear = case.linear,
                    scale = case.scale,
                    baseline = case.baseline ?: (case.cellHeight * 0.8f),
                )
            var inked = 0
            var unlike = 0
            for (y in 0 until canvas.height) for (x in 0 until canvas.width) {
                if (canvas.at(x, y) and 0xFF > 0) inked++
                if (gl.at(x, y) and 0xFFFFFF != canvas.at(x, y) and 0xFFFFFF) unlike++
            }
            assertTrue("$case: the rows have ink", inked > 3000)
            assertEquals("$case: pixels unlike drawLine's, of $inked inked", 0, unlike)
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun glDeadKeysDrawWhereTheCanvasRendererDrawsThem() {
        // A pending dead key is a glyph over the cursor's cell, as upstream termlib's
        // drawPendingDeadChar draws it: in
        // the cell's text color, plain, from the atlas at the cell's quarter pixel. Every pixel
        // matches the Canvas
        // reference's (dark on light, within 64 levels).
        for ((name, case) in
            listOf(
                "an acute on a blank" to Triple("ab ", 2, 0xB4),
                "a grave over a letter" to Triple("xy", 0, 0x60),
                "a circumflex at a fractional cell" to Triple("abcd ", 4, 0x5E),
                "a diaeresis" to Triple("     ", 3, 0xA8),
                // What Android's key maps give for dead keys, some from fallback fonts, and some
                // hanging below the baseline.
                "a modifier grave" to Triple("ab ", 2, 0x2CB),
                "a modifier circumflex" to Triple("ab ", 2, 0x2C6),
                "a small tilde" to Triple("ab ", 2, 0x2DC),
                "a cedilla" to Triple("ab ", 2, 0xB8),
                "an ogonek" to Triple("ab ", 2, 0x2DB),
            )) for (reverse in listOf(false, true)) {
            val (gl, canvas) =
                terminalGlDeadKeyImagesForTesting(case.first, case.second, case.third, reverse)
            val (plain, _) =
                terminalGlDeadKeyImagesForTesting(case.first, case.second, 0x20, reverse)
            var unlike = 0
            var far = 0
            var accent = 0
            for (y in 0 until canvas.height) for (x in 0 until canvas.width) {
                val a = gl.at(x, y)
                val b = canvas.at(x, y)
                if (a and 0xFFFFFF != b and 0xFFFFFF) unlike++
                if (
                    (0..16 step 8).any {
                        kotlin.math.abs((a ushr it and 0xFF) - (b ushr it and 0xFF)) > 64
                    }
                )
                    far++
                if (a != plain.at(x, y)) accent++
            }
            val label = "$name${if (reverse) ", reversed" else ""}"
            assertTrue("$label: the accent has ink", accent > 4)
            // Dark on light, Skia's text gamma differs from the atlas's tinted coverage, for all GL
            // text:
            // edges may then differ, but within 64 levels.
            if (reverse)
                assertEquals("$label: pixels beyond 64 levels of the Canvas reference's", 0, far)
            else assertEquals("$label: pixels unlike the Canvas reference's", 0, unlike)
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun glDesktopDrawsChromeAndTerminalsInLayerOrder() {
        // Two overlapping tiles on a desktop: each one's chrome under and over its terminal, the
        // higher tile over the lower one's terminal and chrome, the background around them.
        val background = 0xFF191919.toInt()
        val red = 0xFFFF0000.toInt()
        val title =
            com.tntmux.terminal.termlib.terminalGlImageForTesting(
                "title",
                40,
                8,
                IntArray(40 * 8) { red },
            )
        val chrome =
            com.tntmux.terminal.gl.TerminalGlChrome(
                background,
                listOf(
                    com.tntmux.terminal.gl.TerminalGlChromeLayer(
                        0f,
                        listOf(
                            com.tntmux.terminal.gl.TerminalGlFill(
                                10,
                                10,
                                110,
                                90,
                                0xFF2B2B2B.toInt(),
                            ),
                            com.tntmux.terminal.gl.TerminalGlPicture(12, 12, title),
                        ),
                        over =
                            listOf(
                                com.tntmux.terminal.gl.TerminalGlFill(
                                    100,
                                    80,
                                    110,
                                    90,
                                    0xFF808080.toInt(),
                                ),
                            ),
                    ),
                    com.tntmux.terminal.gl.TerminalGlChromeLayer(
                        1f,
                        listOf(
                            com.tntmux.terminal.gl.TerminalGlFill(
                                60,
                                50,
                                190,
                                150,
                                0xFF3C3C3C.toInt(),
                            ),
                        ),
                        over =
                            listOf(com.tntmux.terminal.gl.TerminalGlFill(170, 130, 180, 140, -1)),
                    ),
                ),
            )
        val lower =
            com.tntmux.terminal.termlib.TerminalGlDesktopTerminalForTesting(
                listOf("AAAA", "AAAA"),
                20,
                30,
                intArrayOf(20, 30, 100, 80),
                0f,
            )
        val upper =
            com.tntmux.terminal.termlib.TerminalGlDesktopTerminalForTesting(
                listOf("BBBBB"),
                120,
                60,
                intArrayOf(120, 60, 180, 140),
                1f,
            )
        val desktop =
            com.tntmux.terminal.termlib.terminalGlDesktopImageForTesting(
                200,
                160,
                chrome,
                listOf(lower, upper),
            )
        assertEquals("the background around the tiles", background, desktop.at(5, 5))
        assertEquals("the lower tile's chrome", 0xFF2B2B2B.toInt(), desktop.at(15, 25))
        for (y in 12 until 20) for (x in 12 until 52) assertEquals(
            "its title, pixel for pixel, at $x, $y",
            red,
            desktop.at(x, y),
        )
        // The lower terminal draws exactly as a terminal alone does, where nothing covers it.
        val (alone, _) = terminalGlImagesForTesting(lower.rows, 10f, 20f, 16f)
        for (y in 0 until 20) for (x in 0 until 40) {
            assertEquals("the lower terminal at $x, $y", alone.at(x, y), desktop.at(20 + x, 30 + y))
        }
        assertTrue(
            "it has ink",
            (0 until 20).sumOf { y -> (0 until 40).count { x -> alone.at(x, y) and 0xFF > 128 } } >
                20,
        )
        assertEquals(
            "the higher tile covers the lower terminal",
            0xFF3C3C3C.toInt(),
            desktop.at(65, 55),
        )
        assertEquals("and the lower tile's grip", 0xFF3C3C3C.toInt(), desktop.at(105, 85))
        assertTrue(
            "the higher terminal has ink",
            (60 until 80).sumOf { y ->
                (120 until 170).count { x -> desktop.at(x, y) and 0xFF > 128 }
            } > 20,
        )
        assertEquals("its own background below its rows", 0xFF000000.toInt(), desktop.at(125, 100))
        assertEquals("its chrome over it", -1, desktop.at(175, 135))
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun glDesktopPreviewDrawsWhatIsPlacedMovedAndScaled() {
        // A camera move in progress draws the placed desktop moved and scaled, from the rasters it
        // has.
        val background = 0xFF191919.toInt()
        val red = 0xFFFF0000.toInt()
        val title =
            com.tntmux.terminal.termlib.terminalGlImageForTesting(
                "title",
                40,
                8,
                IntArray(40 * 8) { red },
            )
        val chrome =
            com.tntmux.terminal.gl.TerminalGlChrome(
                background,
                listOf(
                    com.tntmux.terminal.gl.TerminalGlChromeLayer(
                        0f,
                        listOf(
                            com.tntmux.terminal.gl.TerminalGlFill(
                                10,
                                10,
                                110,
                                90,
                                0xFF2B2B2B.toInt(),
                            ),
                            com.tntmux.terminal.gl.TerminalGlPicture(12, 12, title),
                        ),
                        // Over the lower terminal's background, right of its grid.
                        over =
                            listOf(
                                com.tntmux.terminal.gl.TerminalGlFill(
                                    64,
                                    34,
                                    84,
                                    44,
                                    0x80FFFFFF.toInt(),
                                ),
                            ),
                    ),
                    com.tntmux.terminal.gl.TerminalGlChromeLayer(
                        1f,
                        listOf(
                            com.tntmux.terminal.gl.TerminalGlFill(
                                60,
                                50,
                                190,
                                150,
                                0xFF3C3C3C.toInt(),
                            ),
                        ),
                    ),
                ),
            )
        val lower =
            com.tntmux.terminal.termlib.TerminalGlDesktopTerminalForTesting(
                listOf("AAAA", "AAAA"),
                20,
                30,
                intArrayOf(20, 30, 100, 80),
                0f,
            )
        val upper =
            com.tntmux.terminal.termlib.TerminalGlDesktopTerminalForTesting(
                listOf("BBBBB"),
                120,
                60,
                intArrayOf(120, 60, 180, 140),
                1f,
            )
        fun image(
            preview: com.tntmux.terminal.gl.TerminalGlPreview =
                com.tntmux.terminal.gl.TerminalGlPreview.NONE,
        ) =
            com.tntmux.terminal.termlib.terminalGlDesktopImageForTesting(
                200,
                160,
                chrome,
                listOf(lower, upper),
                preview,
            )
        val settled = image()
        // A pan: every pixel moves whole, the background comes in behind; a fractional one moves it
        // all alike.
        val panned = image(com.tntmux.terminal.gl.TerminalGlPreview(1f, 7f, -3f))
        assertTrue(
            panned.pixels.contentEquals(
                image(com.tntmux.terminal.gl.TerminalGlPreview(1f, 7.4f, -2.6f)).pixels,
            ),
        )
        for (y in 0 until 160) for (x in 0 until 200) {
            val inside = x - 7 in 0 until 200 && y + 3 in 0 until 160
            assertEquals(
                "panned at $x, $y",
                if (inside) settled.at(x - 7, y + 3) else background,
                panned.at(x, y),
            )
        }
        // A zoom about the corner, moved: a desktop pixel v lands at 2v - 40 across and 2v - 20
        // down.
        val zoomed = image(com.tntmux.terminal.gl.TerminalGlPreview(2f, -40f, -20f))
        for (y in 4 until 20) for (x in 0 until 64) assertEquals(
            "the title, stretched, at $x, $y",
            red,
            zoomed.at(x, y),
        )
        assertEquals("below it the tile's surface", 0xFF2B2B2B.toInt(), zoomed.at(10, 22))
        assertEquals("the higher tile", 0xFF3C3C3C.toInt(), zoomed.at(80, 130))
        assertEquals(
            "the lower terminal's background left of it",
            0xFF000000.toInt(),
            zoomed.at(79, 130),
        )
        assertEquals(
            "the translucent chrome over the lower terminal",
            settled.at(70, 40),
            zoomed.at(100, 60),
        )
        assertTrue(settled.at(70, 40) != 0xFF000000.toInt())
        assertEquals("left of its edge", 0xFF000000.toInt(), zoomed.at(87, 60))
        assertEquals("right of it", settled.at(70, 40), zoomed.at(88, 60))
        // The lower terminal's glyphs, from their rasters: about four times their pixels.
        fun ink(
            image: com.tntmux.terminal.termlib.TerminalGlImageForTesting,
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
        ) =
            (top until bottom).sumOf { y ->
                (left until right).count { x -> image.at(x, y) and 0xFF > 128 }
            }
        val alone = ink(settled, 20, 30, 60, 70)
        val doubled = ink(zoomed, 0, 40, 80, 120)
        assertTrue(
            "ink $alone, doubled $doubled",
            alone > 20 && doubled in alone * 7 / 2..alone * 9 / 2,
        )
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun glShapedLayoutsLastWhileTheirParagraphsDoAndWriteNoComposeState() {
        val shaper = TerminalGlShaperForTesting()
        val rtl = "\u05e9\u05dc\u05d5\u05dd"
        assertEquals(listOf(listOf(3, 2, 1, 0), null), shaper.frame(emptyList(), listOf(rtl, "ab")))
        val layout = shaper.layouts[0]
        shaper.frame(emptyList(), listOf(rtl, "cd"))
        assertSame(
            "another line changing leaves the paragraph's layout (and its rasters) as they were",
            layout,
            shaper.layouts[0],
        )
        assertEquals(
            "back in history, history rows shape too",
            listOf(listOf(3, 2, 1, 0), null),
            shaper.frame(listOf(rtl), listOf("ab", "cd"), position = 1),
        )
        assertEquals(
            "shaping writes no Compose state, live or back in history",
            0,
            shaper.globalWrites,
        )
        // A wrapped paragraph shapes as one: a right-to-left letter on its first row lays out its
        // last row too, three
        // rows away. Plain again, none of it shapes.
        val rows = listOf("abcdef", "ghijkl", "mnopqr", "stu")
        val wrapped = setOf(0, 1, 2)
        assertTrue(
            shaper.frame(emptyList(), listOf("\u05d0bcdef") + rows.drop(1), wrapped = wrapped).all {
                it != null
            },
        )
        assertTrue(shaper.frame(emptyList(), rows, wrapped = wrapped).all { it == null })
        // Unwrapped, the letter's row is its own paragraph.
        assertEquals(
            listOf(true, false, false, false),
            shaper.frame(emptyList(), listOf("\u05d0bcdef") + rows.drop(1)).map { it != null },
        )
    }

    @Test
    fun glHistoryScrollsAndKeepsItsLinesAsOutputArrives() {
        val terminal =
            org.connectbot.terminal.TerminalEmulatorFactory.create(
                initialRows = 3,
                initialCols = 10,
            )
        terminal.batchForTesting {
            writeInput((1..8).joinToString("\r\n") { "L$it" }.encodeToByteArray())
        }
        val history = terminal.glHistoryForTesting()
        history.update()
        assertEquals(listOf("L6", "L7", "L8"), history.rows())
        assertEquals(false to false, history.cursorHidden)
        val screen = history.cells()
        history.scroll(2)
        assertEquals("a move asks for a frame", 1, history.moves)
        assertEquals(listOf("L4", "L5", "L6"), history.rows())
        assertEquals(
            "back in history the cursor hides and stops blinking",
            true to true,
            history.cursorHidden,
        )
        assertSame(
            "history lines keep their cells: L6 moved down two rows",
            screen[0],
            history.cells()[2],
        )
        terminal.batchForTesting { writeInput("\r\nL9\r\nL10".encodeToByteArray()) }
        history.update()
        assertEquals("output keeps the view on its lines", listOf("L4", "L5", "L6"), history.rows())
        assertEquals(4, history.controller.scrollbackPosition)
        history.scroll(Int.MAX_VALUE)
        assertEquals("the oldest line at the top", listOf("L1", "L2", "L3"), history.rows())
        assertEquals(history.controller.maxScrollback, history.controller.scrollbackPosition)
        history.scroll(Int.MIN_VALUE)
        assertEquals(listOf("L8", "L9", "L10"), history.rows())
        assertEquals(false to false, history.cursorHidden)
        val moves = history.moves
        history.scroll(-1)
        assertEquals("at the bottom already: no frame", moves, history.moves)
        terminal.batchForTesting { writeInput("\r\nL11".encodeToByteArray()) }
        history.update()
        assertEquals(
            "at the bottom the view follows output",
            listOf("L9", "L10", "L11"),
            history.rows(),
        )
    }

    @Test
    fun glHistoryMatchesTerminalScreenStateThroughSeededMovesOutputAndResizes() {
        // The GL history keeps its own copy of TerminalScreenState's rule; both see the same
        // snapshots and moves.
        for (seed in 1..6) {
            val random = kotlin.random.Random(seed)
            val terminal =
                org.connectbot.terminal.TerminalEmulatorFactory.create(
                    initialRows = 5,
                    initialCols = 12,
                )
            val history = terminal.glHistoryForTesting()
            var line = 0
            repeat(80) { step ->
                when (if (step == 40) -1 else random.nextInt(6)) {
                    // Past the 1000-line history cap, back in history: the viewed line may be
                    // evicted.
                    -1 -> {
                        history.scroll(random.nextInt(1, 40))
                        history.update()
                        terminal.batchForTesting {
                            writeInput(
                                (1..1100).joinToString("") { "\r\nL${++line}" }.encodeToByteArray(),
                            )
                        }
                    }
                    0,
                    1 ->
                        terminal.batchForTesting {
                            writeInput(
                                (1..random.nextInt(1, 9))
                                    .joinToString("") { "\r\nL${++line}" }
                                    .encodeToByteArray(),
                            )
                        }
                    2 -> history.scroll(random.nextInt(-6, 7))
                    3 -> history.scroll(if (random.nextBoolean()) Int.MAX_VALUE else Int.MIN_VALUE)
                    4 -> {
                        // A taller screen takes the newest history back; a shorter one pushes rows
                        // into it.
                        val rows = random.nextInt(3, 9)
                        terminal.batchForTesting { resize(rows, 12) }
                    }
                    else -> history.scroll(random.nextInt(1, 3))
                }
                history.update()
                assertEquals(
                    "seed $seed, step $step: position",
                    history.composePosition,
                    history.controller.scrollbackPosition,
                )
                assertEquals("seed $seed, step $step: rows", history.composeRows(), history.rows())
            }
        }
    }

    @Test
    fun glCursorsAreABlockAnUnderlineOrABarAndCoverAWideCellWhole() {
        assertEquals(
            "a block over its cell",
            listOf(20f, 0f, 10f, 20f),
            terminalGlCursorForTesting("abc", 2, 0),
        )
        assertEquals(
            "an underline along its foot",
            listOf(20f, 20f * .85f, 10f, 20f - 20f * .85f),
            terminalGlCursorForTesting("abc", 2, 1),
        )
        assertEquals(
            "a bar at its left",
            listOf(20f, 0f, 20f + 10f * .15f - 20f, 20f),
            terminalGlCursorForTesting("abc", 2, 2),
        )
        assertEquals(
            "on a wide cell's second column, the whole wide cell",
            listOf(0f, 0f, 20f, 20f),
            terminalGlCursorForTesting("\u4e2dx", 1, 0, wide = setOf("\u4e2d")),
        )
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun glCursorsInShapedRowsSitAtTheirVisualColumns() {
        // Right to left, the first letter shows last, and a bar sits on its right, leading side.
        assertEquals(
            "a block at the visual column",
            listOf(30f, 0f, 10f, 20f),
            terminalGlCursorForTesting("\u05e9\u05dc\u05d5\u05dd", 0, 0),
        )
        assertEquals(
            "a bar on the leading side",
            listOf(40f - 10f * .15f, 0f, 10f * .15f, 20f),
            terminalGlCursorForTesting("\u05e9\u05dc\u05d5\u05dd", 0, 2),
        )
        // A mixed row: left-to-right cells stay put, the right-to-left run reverses after them.
        assertEquals(
            "a left-to-right cell",
            listOf(0f, 0f, 10f, 20f),
            terminalGlCursorForTesting("ab \u05e9\u05dc\u05d5\u05dd", 0, 0),
        )
        assertEquals(
            "the run's first letter, last",
            listOf(60f, 0f, 10f, 20f),
            terminalGlCursorForTesting("ab \u05e9\u05dc\u05d5\u05dd", 3, 0),
        )
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun glDecorationsLieWhereTheCanvasRendererDrawsThem() {
        // At whole and fractional row heights, each cell's lines stretch across its whole pixels,
        // so coverage can differ by a few levels from the Canvas pass's; down, they lie in the
        // same pixel rows, below the cell too where small text's double and curly underlines
        // overhang it.
        for (font in listOf(30f, 13f, 16.5f)) {
            for ((flags, name) in
                listOf(
                    (1 shl 1) to "single",
                    (2 shl 1) to "double",
                    128 to "strikethrough",
                    ((1 shl 1) or 128) to "single with strikethrough",
                )) {
                val (gl, canvas) = terminalGlDecorationProfilesForTesting(flags, font)
                assertEquals(
                    "$font px, $name: the same rows",
                    canvas.map { it > 0 },
                    gl.map { it > 0 },
                )
                assertTrue(
                    "$font px, $name: coverage within 4 levels: $gl against $canvas",
                    gl.indices.all { kotlin.math.abs(gl[it] - canvas[it]) <= 4 },
                )
            }
            // A curly line's slopes stretch with its cell; it spans the same rows.
            val (gl, canvas) =
                terminalGlDecorationProfilesForTesting(3 shl 1, font, wholeRows = true)
            fun inked(profile: List<Int>) =
                profile.indices.filter { profile[it] > 0 }.let { it.first() to it.last() }
            assertEquals("$font px, curly", inked(canvas), inked(gl))
        }
    }

    @Test
    fun snapshotsPublishAtTheDisplayRateWithinBounds() {
        assertEquals(8_333_333L, terminalSnapshotIntervalNanos(120f))
        assertEquals(8_333_333L, terminalSnapshotIntervalNanos(240f))
        assertEquals(16_666_667L, terminalSnapshotIntervalNanos(60f))
        assertEquals(11_111_111L, terminalSnapshotIntervalNanos(90f))
        for (invalid in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) assertEquals(
            16_666_667L,
            terminalSnapshotIntervalNanos(invalid),
        )
    }

    /**
     * The scroll ops' gate: scrolls that read no moved rows give exactly the snapshots of reading
     * them all.
     */
    @Test
    fun seededScrollStreamsGiveIdenticalSnapshotsWhetherMovedRowsAreReadOrKept() {
        fun TerminalEmulator.run(batch: List<StreamOp>, ops: Boolean) {
            setTerminalScrollOpsForTesting(ops)
            batchForTesting {
                for (op in batch) {
                    val bytes = op.bytes
                    if (bytes != null) writeInput(bytes.encodeToByteArray())
                    else resize(op.rows, op.cols)
                }
            }
        }
        var handled = 0L
        var reused = 0L
        val read = longArrayOf(0, 0)
        try {
            for (seed in 1..8) {
                val kept =
                    org.connectbot.terminal.TerminalEmulatorFactory.create(
                        initialRows = 6,
                        initialCols = 16,
                    )
                val reread =
                    org.connectbot.terminal.TerminalEmulatorFactory.create(
                        initialRows = 6,
                        initialCols = 16,
                    )
                try {
                    val stream = scrollStream(seed, 300)
                    for ((index, batch) in stream.withIndex()) {
                        val before = terminalScrollOpCountsForTesting()
                        kept.run(batch, ops = true)
                        val after = terminalScrollOpCountsForTesting()
                        reread.run(batch, ops = false)
                        handled += after.first - before.first
                        reused += after.second - before.second
                        read[0] += after.third - before.third
                        read[1] += terminalScrollOpCountsForTesting().third - after.third
                        val recent = stream.subList(maxOf(0, index - 3), index + 1)
                        assertEquals(
                            "seed $seed, batch $index: $recent",
                            reread.screenForTesting(scrollback = 12),
                            kept.screenForTesting(scrollback = 12),
                        )
                        // Against libvterm's own screen too: reading every row again changes
                        // nothing.
                        val shown = kept.screenForTesting(scrollback = 0)
                        kept.rereadScreenForTesting()
                        assertEquals(
                            "seed $seed, batch $index, read again: $recent",
                            shown,
                            kept.screenForTesting(scrollback = 0),
                        )
                    }
                    assertEquals(
                        "seed $seed: the whole history",
                        reread.screenForTesting(),
                        kept.screenForTesting(),
                    )
                } finally {
                    kept.close()
                    reread.close()
                }
            }
        } finally {
            setTerminalScrollOpsForTesting(true)
        }
        // The streams damage most rows anyway; aScrollReadsOnlyTheRowsItExposes… measures the
        // saving.
        val counts =
            "moves kept $handled, scrollback lines reused $reused, cells read ${read.toList()}"
        assertTrue(counts, handled > 400 && reused > 400 && read[0] < read[1])
    }

    /** Counts are moves kept, scrollback lines that reused the screen's cells, and cells read. */
    @Test
    fun aScrollReadsOnlyTheRowsItExposesAndTheWrapFlagsItChanges() {
        val terminal =
            org.connectbot.terminal.TerminalEmulatorFactory.create(
                initialRows = 24,
                initialCols = 40,
            )
        fun counts(write: String, ops: Boolean = true): Triple<Long, Long, Long> {
            setTerminalScrollOpsForTesting(ops)
            val before = terminalScrollOpCountsForTesting()
            terminal.batchForTesting { writeInput(write.encodeToByteArray()) }
            val after = terminalScrollOpCountsForTesting()
            return Triple(
                after.first - before.first,
                after.second - before.second,
                after.third - before.third,
            )
        }
        try {
            counts((1..24).joinToString("\r\n") { "line $it" })
            // One line: the new bottom row's 40 cells are read, and for their wrap flags two cells
            // of the last moved row and one of the row above it, not the other 22 rows. The line
            // scrolled off keeps its cells in the scrollback.
            assertEquals(Triple(1L, 1L, 43L), counts("\r\nnext"))
            assertEquals(Triple(0L, 0L, 960L), counts("\r\nold path", ops = false))
            // Three lines in one write are one move.
            assertEquals(Triple(1L, 3L, 123L), counts("\r\n\r\n\r\nthree"))
            // A scroll region moves only its rows: the flags of the rows above it change too.
            assertEquals(Triple(1L, 0L, 46L), counts("\u001b[5;10r\u001b[10;1H\r\nregion\u001b[r"))
            fun row(index: Int) =
                terminal
                    .screenForTesting(scrollback = 0)[index]
                    .substringAfter(' ')
                    .substringBefore(" |")
                    .trimEnd('\u0000', ' ')
            assertEquals(
                listOf(
                    "line 9",
                    "line 11",
                    "line 12",
                    "line 13",
                    "line 14",
                    "line 15",
                    "region",
                    "line 16",
                ),
                (3..10).map(::row),
            )
            // Side margins move part of each row: every moved row is read, as before.
            assertEquals(
                0L,
                counts("\u001b[?69h\u001b[2;20s\u001b[24;2H\r\nside\u001b[s\u001b[?69l").first,
            )
        } finally {
            setTerminalScrollOpsForTesting(true)
            terminal.close()
        }
    }

    @Test
    fun scrollsBothWaysInOneWriteAndMarginsOrSavedCursorsAResizeLeavesOutsideKeepTheScreenExact() {
        val terminal =
            org.connectbot.terminal.TerminalEmulatorFactory.create(
                initialRows = 5,
                initialCols = 10,
            )
        fun rows() =
            terminal.screenForTesting(scrollback = 0).dropLast(1).map {
                it.substringAfter(' ').substringBefore(" |").trimEnd('\u0000', ' ')
            }
        fun write(text: String) = terminal.batchForTesting { writeInput(text.encodeToByteArray()) }
        try {
            // Up two then down one blanks the top row: one merged move up by one would keep L2.
            write("L1\r\nL2\r\nL3\r\nL4\r\nL5\u001b[2S\u001b[1T")
            assertEquals(listOf("", "L3", "L4", "L5", ""), rows())
            // Down past the bottom empties the screen, its lines leaving by the bottom, not into
            // history; up again moves only blank rows. Up past the top sends every line to history.
            fun history() =
                terminal.screenForTesting().size - terminal.screenForTesting(scrollback = 0).size
            val pushed = history()
            write("\u001b[9T\u001b[2S")
            assertEquals(listOf("", "", "", "", ""), rows())
            assertEquals(pushed + 2, history())
            write("\u001b[9S")
            assertEquals(pushed + 7, history())
            // A sideways shift by the full width empties a row, which isn't history either.
            write("\u001b[HTOP\u001b[H\u001b[99P")
            assertEquals(pushed + 7, history())
            assertEquals("", rows()[0])
            // Margins on rows 4–5 and columns 7–9, then two rows and five columns: both would be
            // inverted, scrolling a negative extent (heap corruption); they become the whole
            // screen.
            write("\u001b[H1\r\n2\r\n3\r\n4\r\n5\u001b[4;5r\u001b[?69h\u001b[7;9s")
            terminal.batchForTesting { resize(2, 5) }
            write("\u001b[2;1H\r\nX")
            assertEquals(listOf("5", "X"), rows())
            // A cursor saved below and right of a smaller screen comes back on it (text there
            // read and wrote line info past the screen).
            terminal.batchForTesting { resize(6, 10) }
            write("\u001b[6;9H\u001b7")
            terminal.batchForTesting { resize(2, 5) }
            write("\u001b[2J\u001b8Z")
            assertEquals(1 to 4, terminal.cursorForTesting())
            assertTrue(rows()[1].endsWith("Z"))
        } finally {
            terminal.close()
        }
    }

    @Test
    fun aResizeRestoresAHistoryLineWhoseWideGlyphStraddlesTheNarrowerEdge() {
        val terminal =
            org.connectbot.terminal.TerminalEmulatorFactory.create(
                initialRows = 3,
                initialCols = 20,
            )
        fun rows() =
            terminal.screenForTesting(scrollback = 0).dropLast(1).map {
                it.substringAfter(' ').substringBefore(" |").trimEnd('\u0000', ' ')
            }
        try {
            terminal.batchForTesting {
                writeInput("abcdefghi漢xyz\r\n1\r\n2\r\n3".encodeToByteArray())
            }
            // History keeps the line 20 columns wide. Ten columns end within its glyph at 9–10,
            // so the restore when rows grow blanks that column (it failed the resize before).
            terminal.batchForTesting { resize(3, 10) }
            terminal.batchForTesting { resize(6, 10) }
            assertEquals(listOf("abcdefghi", "1", "2", "3", "", ""), rows())
        } finally {
            terminal.close()
        }
    }

    @Test
    fun imeContextKeepsOnlyIdentifiableSoftWrappedInput() {
        fun context(
            rows: List<String>,
            col: Int,
            wrapped: Set<Int> = emptySet(),
            start: Pair<Int, Int>? = null,
        ) =
            com.tntmux.terminal.termlib.imeContextForTesting(
                rows.map { text ->
                    text.codePoints().toArray().map { String(Character.toChars(it)) }
                },
                rows.lastIndex,
                col,
                wrapped,
                commandStart = start,
            )
        for (marker in listOf("$ ", "# ", "% ", "> ", "❯ ")) {
            assertEquals("hello", context(listOf(marker + "hello", ""), 0, setOf(0)).second)
            assertEquals("hello", context(listOf(marker + "hel", "lo rest"), 2, setOf(0)).second)
            assertEquals(
                "hello world",
                context(listOf(marker + "hel", "lo wor", "ld"), 2, setOf(0, 1)).second,
            )
            assertEquals("hello ", context(listOf(marker + "hello ", ""), 0, setOf(0)).second)
        }
        // No hard newline joins, inferred input regions, or copying the prompt/unterminated output
        // into the editable.
        assertEquals("lo", context(listOf("$ hel", "lo"), 2).second)
        assertEquals("lo", context(listOf("unknown hel", "lo"), 2, setOf(0)).second)
        assertEquals("ls", context(listOf("out% ------", "host% ls"), 8, setOf(0)).second)
        assertEquals("lo", context(listOf("$ echo > hel", "lo"), 2, setOf(0)).second)
        assertEquals("next", context(listOf("$ old", "$ next"), 6).second)
        assertEquals("", context(listOf("$ old", ""), 0).second)
        // OSC 133 is authoritative, even with prompt-like text in the command or a custom prompt.
        assertEquals(
            "echo > hello",
            context(listOf("host: echo > hel", "lo"), 2, setOf(0), 0 to 6).second,
        )
        assertEquals("lo", context(listOf("$ hel", "lo"), 2, setOf(0), 1 to 0).second)
        for (word in listOf("中华人民共和国", "ภาษาไทย", "שלום", "e\u0301", "😀")) {
            val split = word.offsetByCodePoints(0, 1)
            val c =
                context(
                    listOf("$ " + word.substring(0, split), word.substring(split)),
                    word.length - split,
                    setOf(0),
                )
            assertEquals(word, c.second)
            assertEquals("$ " + word, c.first)
        }
        val wide =
            com.tntmux.terminal.termlib.imeContextForTesting(
                listOf(listOf("$", " ", "界"), listOf("😀", "x")),
                1,
                2,
                setOf(0),
                setOf("界", "😀"),
            )
        assertEquals("界😀", wide.second) // column 2 is after the double-width emoji, before x.
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun wholePixelFontsAreTheLargestSizesAtOrBelowWhoseRowsAreWholePixelsTall() {
        val geometry =
            com.tntmux.terminal.gl.TerminalFontGeometry(android.graphics.Typeface.MONOSPACE)
        // Text sizes in dp, densities, and desktop zooms the app meets.
        for (dp in listOf(8f, 10f, 12f, 13.5f, 14f, 16f, 18f, 20f)) for (density in
            listOf(2f, 2.25f, 2.625f, 2.75f, 3f, 3.5f)) {
            for (zoom in listOf(.25f, .5f, .75f, 1f, 1.3f, 2f, 4f)) {
                val font = dp * density * zoom
                val whole = geometry.wholePixelFont(font)
                val height = geometry.cellHeight(whole)
                assertEquals(
                    "$font: a whole number of pixels",
                    Math.round(height).toFloat(),
                    height,
                    0f,
                )
                assertTrue("$font: never larger", whole <= font)
                assertTrue("$font: the largest such", geometry.cellHeight(font) < height + 1f)
            }
        }
        // A cell under a pixel keeps its size; a height far from whole stays fractional.
        assertEquals(.3f, geometry.wholePixelFont(.3f), 0f)
        val ratio = geometry.cellHeight(100f) / 100f
        assertEquals(16.5f, geometry.cellHeight(16.5f / ratio), 1e-4f)
        // Sizes a float step either side of the snap's edges, where rounding decides.
        for (whole in listOf(2, 9, 11, 13, 27, 40, 130, 300, 511)) for (edge in
            listOf(-1e-3f, 1e-3f)) {
            val at = (whole + edge) / ratio
            for (font in listOf(Math.nextDown(at), at, Math.nextUp(at))) {
                val snapped = geometry.wholePixelFont(font)
                val height = geometry.cellHeight(snapped)
                assertEquals(
                    "$font: a whole number of pixels",
                    Math.round(height).toFloat(),
                    height,
                    0f,
                )
                assertTrue("$font: never larger", snapped <= font)
                assertTrue("$font: the largest such", geometry.cellHeight(font) < height + 1f)
            }
        }
    }

    @Test
    fun softWrapCopyKeepsWrittenSpacesAndSkipsUnwrittenWideWrapPadding() {
        fun copyRange(
            terminal: TerminalEmulator,
            startRow: Int,
            startCol: Int,
            endRow: Int,
            endCol: Int,
            mode: SelectionMode,
        ): String {
            val history = TerminalGlHistory((terminal as TerminalEmulatorImpl).snapshot.value)
            val selection = TerminalGlSelection(history)
            selection.start(startRow, startCol, word = mode == SelectionMode.WORD, time = 1L)
            selection.extend(endRow, endCol, time = 2L)
            selection.setSelectionMode(mode)
            return selection.text()
        }

        fun copyAll(terminal: TerminalEmulator): String {
            val history = TerminalGlHistory((terminal as TerminalEmulatorImpl).snapshot.value)
            val selection = TerminalGlSelection(history)
            selection.selectAll()
            return selection.text()
        }

        // Written trailing space at a soft wrap survives copy in character, word, and line modes.
        val wrapped =
            org.connectbot.terminal.TerminalEmulatorFactory.create(initialRows = 4, initialCols = 6)
        try {
            wrapped.batchForTesting { writeInput("hello world".encodeToByteArray()) }
            assertEquals(
                "hello world",
                copyRange(wrapped, 0, 0, 1, 4, SelectionMode.CHARACTER),
            )
            assertEquals("hello world", copyRange(wrapped, 0, 0, 1, 0, SelectionMode.WORD))
            assertEquals("hello world", copyRange(wrapped, 0, 0, 1, 0, SelectionMode.LINE))
            assertEquals("hello world", copyAll(wrapped))

            // Multiple written spaces across multiple soft wraps survive; hard breaks still trim.
            wrapped.batchForTesting {
                writeInput("\u001b[2J\u001b[Hab    cd    ef\r\nhard  \r\nend".encodeToByteArray())
            }
            assertEquals("ab    cd    ef\nhard\nend", copyAll(wrapped))
        } finally {
            wrapped.close()
        }

        // Wide character wrapping leaves an unwritten final cell that must not add a space,
        // while a written space before it survives and PackedCells.matches notices transitions.
        val wide =
            org.connectbot.terminal.TerminalEmulatorFactory.create(initialRows = 3, initialCols = 5)
        try {
            wide.batchForTesting { writeInput("1234漢".encodeToByteArray()) }
            assertEquals("1234漢", copyRange(wide, 0, 0, 1, 1, SelectionMode.CHARACTER))
            assertEquals("1234漢", copyRange(wide, 0, 0, 1, 0, SelectionMode.LINE))

            // Writing an explicit space into the previously unwritten cell invalidates matches().
            wide.batchForTesting { writeInput("\u001b[1;5H ".encodeToByteArray()) }
            assertEquals("1234 漢", copyRange(wide, 0, 0, 1, 1, SelectionMode.CHARACTER))

            // Erasing it back to unwritten with EL clears col 4 (and breaks the wrap in libvterm).
            wide.batchForTesting { writeInput("\u001b[1;5H\u001b[K".encodeToByteArray()) }
            assertTrue(
                "EL restores col 4 to unwritten",
                (wide as TerminalEmulatorImpl).snapshot.value.lines[0].cells.unwritten(4),
            )
            assertEquals("1234\n漢", copyRange(wide, 0, 0, 1, 1, SelectionMode.CHARACTER))

            // A written space before the unwritten wide-wrap padding cell survives, and erasing it
            // with ECH keeps the soft wrap while invalidating matches() back to unwritten.
            wide.batchForTesting { writeInput("\u001b[2J\u001b[H123 漢".encodeToByteArray()) }
            assertEquals("123 漢", copyRange(wide, 0, 0, 1, 1, SelectionMode.CHARACTER))
            assertEquals("123 漢", copyRange(wide, 0, 0, 1, 0, SelectionMode.LINE))
            wide.batchForTesting { writeInput("\u001b[1;4H\u001b[1X".encodeToByteArray()) }
            assertEquals("123漢", copyRange(wide, 0, 0, 1, 1, SelectionMode.CHARACTER))
            wide.batchForTesting { writeInput("\u001b[1;4H ".encodeToByteArray()) }
            assertEquals("123 漢", copyRange(wide, 0, 0, 1, 1, SelectionMode.CHARACTER))

            // Pushing into scrollback and popping back on resize preserves written and unwritten
            // cells.
            wide.batchForTesting { writeInput("\u001b[2;3H\r\nA\r\nB\r\nC".encodeToByteArray()) }
            assertTrue(wide.cellRecordRoundTripsForTesting().all { it.second })
            assertEquals("123 漢\nA\nB\nC", copyAll(wide))
            wide.batchForTesting { resize(6, 5) }
            val restored = (wide as TerminalEmulatorImpl).snapshot.value.lines[0].cells
            assertFalse("col 3 is a written space", restored.unwritten(3))
            assertTrue("col 4 stayed unwritten across sb_popline", restored.unwritten(4))

            // PackedCells.from() and PackedCells.empty() mark NUL and empty cells unwritten while
            // keeping explicit spaces written.
            val emptyCells =
                org.connectbot.terminal.PackedCells.empty(
                    2,
                    androidx.compose.ui.graphics.Color.White,
                    androidx.compose.ui.graphics.Color.Black,
                )
            assertTrue(emptyCells.unwritten(0))
            assertTrue(emptyCells.unwritten(1))
            val fromCells =
                org.connectbot.terminal.PackedCells.from(
                    listOf(
                        org.connectbot.terminal.TerminalLine.Cell(
                            'a',
                            fgColor = androidx.compose.ui.graphics.Color.White,
                            bgColor = androidx.compose.ui.graphics.Color.Black,
                        ),
                        org.connectbot.terminal.TerminalLine.Cell(
                            ' ',
                            fgColor = androidx.compose.ui.graphics.Color.White,
                            bgColor = androidx.compose.ui.graphics.Color.Black,
                        ),
                        org.connectbot.terminal.TerminalLine.Cell(
                            '\u0000',
                            fgColor = androidx.compose.ui.graphics.Color.White,
                            bgColor = androidx.compose.ui.graphics.Color.Black,
                        ),
                    ),
                )
            assertFalse(fromCells.unwritten(0))
            assertFalse(fromCells.unwritten(1))
            assertTrue(fromCells.unwritten(2))
        } finally {
            wide.close()
        }
    }

    @Test
    fun scrollbackPreservesPreShiftSoftWrapFlagsAcrossScrollsRegionsAndResizes() {
        fun scrollbackFlags(terminal: TerminalEmulator): List<Pair<String, Boolean>> =
            (terminal as TerminalEmulatorImpl).snapshot.value.scrollback.map {
                it.text.trimEnd('\u0000', ' ') to it.softWrapped
            }

        fun copyAll(terminal: TerminalEmulator): String {
            val history = TerminalGlHistory((terminal as TerminalEmulatorImpl).snapshot.value)
            val selection = TerminalGlSelection(history)
            selection.selectAll()
            return selection.text()
        }

        // Single-line scrolls keep the pre-shift soft-wrap flag of each pushed row.
        val single =
            org.connectbot.terminal.TerminalEmulatorFactory.create(initialRows = 3, initialCols = 5)
        try {
            single.batchForTesting {
                writeInput("aaaaaBB\r\nccccc\r\nddddd\r\neeeee\r\nfffff".encodeToByteArray())
            }
            assertEquals(
                listOf("aaaaa" to true, "BB" to false, "ccccc" to false),
                scrollbackFlags(single),
            )
            assertEquals("aaaaaBB\nccccc\nddddd\neeeee\nfffff", copyAll(single))
        } finally {
            single.close()
        }

        // Multi-line scroll (CSI 2 S) preserves wrap flags across the scrollback/screen boundary.
        val multi =
            org.connectbot.terminal.TerminalEmulatorFactory.create(initialRows = 5, initialCols = 5)
        try {
            multi.batchForTesting {
                writeInput("111112222233333\r\n44444\u001b[2S".encodeToByteArray())
            }
            assertEquals(listOf("11111" to true, "22222" to true), scrollbackFlags(multi))
            assertEquals("111112222233333\n44444", copyAll(multi))
        } finally {
            multi.close()
        }

        // Full-screen scroll (CSI 4 S) leaves the bottom pushed row unwrapped.
        val full =
            org.connectbot.terminal.TerminalEmulatorFactory.create(initialRows = 4, initialCols = 5)
        try {
            full.batchForTesting {
                writeInput("11111222223333344444\u001b[4S".encodeToByteArray())
            }
            assertEquals(
                listOf("11111" to true, "22222" to true, "33333" to true, "44444" to false),
                scrollbackFlags(full),
            )
        } finally {
            full.close()
        }

        // DECSTBM top scroll region (CSI 1;3 r) respects the scroll region's bottom boundary.
        val region =
            org.connectbot.terminal.TerminalEmulatorFactory.create(initialRows = 5, initialCols = 5)
        try {
            region.batchForTesting {
                writeInput("11111222223333344444\u001b[1;3r\u001b[3S".encodeToByteArray())
            }
            assertEquals(
                listOf("11111" to true, "22222" to true, "33333" to false),
                scrollbackFlags(region),
            )
        } finally {
            region.close()
        }

        // Partial DECSTBM top scroll region (CSI 1;3 r + CSI 2 S) keeps the wrap onto surviving
        // row 2 inside the region.
        val partialRegion =
            org.connectbot.terminal.TerminalEmulatorFactory.create(initialRows = 5, initialCols = 5)
        try {
            partialRegion.batchForTesting {
                writeInput("11111222223333344444\u001b[1;3r\u001b[2S".encodeToByteArray())
            }
            assertEquals(
                listOf("11111" to true, "22222" to true),
                scrollbackFlags(partialRegion),
            )
        } finally {
            partialRegion.close()
        }

        // Vertical shrink resize pushing multiple rows preserves each row's pre-resize wrap flag.
        val shrink =
            org.connectbot.terminal.TerminalEmulatorFactory.create(initialRows = 5, initialCols = 5)
        try {
            shrink.batchForTesting {
                writeInput("1111122\r\n3333344444\r\n55".encodeToByteArray())
            }
            shrink.batchForTesting { resize(2, 5) }
            assertEquals(
                listOf("11111" to true, "22" to false, "33333" to true),
                scrollbackFlags(shrink),
            )
            assertEquals("1111122\n3333344444\n55", copyAll(shrink))
        } finally {
            shrink.close()
        }

        // One-row screen scrolls without reading past the single row.
        val oneRow =
            org.connectbot.terminal.TerminalEmulatorFactory.create(initialRows = 1, initialCols = 5)
        try {
            oneRow.batchForTesting { writeInput("1111122222\r\n33".encodeToByteArray()) }
            assertEquals(listOf("11111" to false, "22222" to false), scrollbackFlags(oneRow))
        } finally {
            oneRow.close()
        }
    }

    /** One write, or a resize to [rows]×[cols], in a seeded scroll stream. */
    private class StreamOp(val bytes: String? = null, val rows: Int = 0, val cols: Int = 0) {
        override fun toString() =
            bytes?.replace("\u001b", "ESC")?.let { "'$it'" } ?: "resize $rows×$cols"
    }

    /**
     * Batches of everything that moves rows: line feeds, index and reverse index, scroll regions
     * (with side margins too), inserted and deleted lines, scrolls both ways by more than the
     * screen, erases, the alternate screen, and resizes, among styled, wide, combining, wrapped,
     * and linked text.
     */
    private fun scrollStream(seed: Int, batches: Int): List<List<StreamOp>> {
        val random = kotlin.random.Random(seed)
        var rows = 6
        var cols = 16
        var link = 0
        fun n() = random.nextInt(1, rows + 3)
        fun text(): String =
            when (random.nextInt(9)) {
                0 ->
                    "\u001b[3${random.nextInt(8)};4${random.nextInt(8)}m${random.nextInt(1000)}\u001b[0m"
                1 -> "\u001b[1;7mbold\u001b[0m"
                2 -> "漢字"
                3 -> "e\u0301x"
                4 -> "\uD83D\uDE00"
                5 -> "\u001b]8;;http://h/${++link}\u001b\\link$link\u001b]8;;\u001b\\"
                6 -> "w".repeat(cols + random.nextInt(cols))
                7 -> "\u001b[4${random.nextInt(8)}m\u001b[K\u001b[0m"
                else -> "t${random.nextInt(100)}"
            }
        fun move(): String =
            when (random.nextInt(22)) {
                0,
                1,
                2 -> "\r\n"
                3 -> "\n"
                4 -> "\u001bD"
                5 -> "\u001bM"
                6 -> "\u001bE"
                7 -> "\u001b[${n()}S"
                8 -> "\u001b[${n()}T"
                9 -> "\u001b[${n()}L"
                10 -> "\u001b[${n()}M"
                11 -> "\u001b[${random.nextInt(1, 4)}@\u001b[${random.nextInt(1, 4)}P\u001b[2X"
                12 -> "\u001b[${random.nextInt(1, rows + 1)};${random.nextInt(1, cols + 1)}H"
                13 ->
                    random.nextInt(1, rows).let { top ->
                        "\u001b[$top;${random.nextInt(top + 1, rows + 1)}r"
                    }
                14 -> "\u001b[r"
                15 ->
                    random.nextInt(1, cols).let { left ->
                        "\u001b[?69h\u001b[$left;${random.nextInt(left + 1, cols + 1)}s"
                    }
                16 -> "\u001b[s\u001b[?69l"
                17 ->
                    listOf(
                            "\u001b[J",
                            "\u001b[1J",
                            "\u001b[2J",
                            "\u001b[K",
                            "\u001b[1K",
                            "\u001b[3J",
                        )
                        .random(random)
                18 -> if (random.nextBoolean()) "\u001b[?1049h" else "\u001b[?1049l"
                19 -> "\u001b[99S"
                20 -> "\u001b[${rows};1H" + "\r\n".repeat(random.nextInt(1, 2 * rows))
                else -> "\u001b[${random.nextInt(1, rows + 1)};1H\u001bM"
            }
        return List(batches) {
            List(if (random.nextInt(3) == 0) 1 else random.nextInt(2, 7)) {
                if (random.nextInt(30) == 0) {
                    rows = random.nextInt(3, 11)
                    cols = random.nextInt(8, 25)
                    StreamOp(rows = rows, cols = cols)
                } else {
                    StreamOp(
                        bytes =
                            (0 until random.nextInt(1, 4)).joinToString("") {
                                if (random.nextBoolean()) text() else move()
                            },
                    )
                }
            }
        }
    }
}
