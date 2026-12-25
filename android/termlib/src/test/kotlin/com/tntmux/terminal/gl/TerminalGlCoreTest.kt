package com.tntmux.terminal.gl

import com.tntmux.terminal.termlib.TerminalGlTileForTesting
import com.tntmux.terminal.termlib.TerminalGlTileForTesting.Companion.DEFAULT_BACKGROUND
import com.tntmux.terminal.termlib.TerminalGlTileForTesting.Companion.FLOATS
import java.util.BitSet
import kotlin.random.Random
import org.connectbot.terminal.TerminalSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The GL renderer's CPU side (docs/rendering.md, "The GL desktop"): slots, instances, the atlas,
 * and damage.
 */
class TerminalGlCoreTest {
    private fun TerminalGlTileForTesting.rows(vararg ids: String) = ids.map { cells(it) }

    private fun TerminalGlTileForTesting.assertConsistent(message: String) {
        assertEquals(
            "$message: every row draws as if built afresh",
            emptyList<Int>(),
            rowsUnlikeAFreshBuild(),
        )
        val slots = slotOfRow()
        assertEquals(
            "$message: each slot draws at the row that draws it",
            slots.indices.toList(),
            slots.map { rowOfSlot()[it] },
        )
    }

    @Test
    fun teardownKeepsPresentationSuspendedUntilAFreshSceneResumesIt() {
        val presentation = TerminalGlPresentation()
        assertFalse(
            "a new surface must not publish its default empty chrome",
            presentation.presenting,
        )
        val oldScene = presentation.resumeToken()!!
        presentation.suspend() // Detach before that scene's queued resume runs.
        assertFalse(presentation.resume(oldScene))
        assertFalse("cleanup's empty scene cannot appear", presentation.presenting)
        val newScene = presentation.resumeToken()!!
        assertTrue(presentation.resume(newScene))
        assertTrue(presentation.presenting)
        assertNull(presentation.resumeToken())
        assertFalse("duplicate resume does not reset damage", presentation.resume(newScene))
        presentation.suspend() // Release/detach after a complete scene was displayed.
        assertFalse(presentation.resume(newScene))
        assertFalse(presentation.presenting)
        assertTrue(presentation.resume(presentation.resumeToken()!!))
        assertTrue(TerminalGlPresentation(initiallyPresenting = true).presenting)
    }

    @Test
    fun redrawCompletionRequiresASuccessfulMatchingFrameAndCancelsExactlyOnce() {
        val redraw = TerminalGlRedraw()
        var completed = 0
        assertFalse(redraw.drawn(true, true))
        redraw.request(Runnable { completed++ })
        repeat(8) {
            assertFalse(redraw.drawn(true, false))
        } // Old buffers never release the window.
        redraw.request(Runnable { completed++ })
        assertFalse(redraw.drawn(false, true)) // A failed swap is not a presented frame.
        assertEquals(0, completed)
        assertTrue(redraw.pending)
        assertFalse(redraw.drawn(true, true))
        assertEquals(2, completed)
        assertFalse(redraw.pending)
        redraw.cancel()
        assertEquals(2, completed)
        redraw.request(Runnable { completed++ })
        redraw.cancel() // Surface destruction/release.
        redraw.cancel()
        assertEquals(3, completed)
        redraw.request(Runnable { completed++ }) // Recreated surface starts with a fresh budget.
        repeat(2) { assertFalse(redraw.drawn(false, false)) }
        assertTrue(redraw.drawn(false, false))
        assertEquals(4, completed)
        assertFalse(redraw.pending)
        redraw.request(Runnable { completed++ })
        repeat(2) { assertFalse(redraw.drawn(true, false, sizeKnown = false)) }
        assertTrue(
            "failed dimension queries also release synchronization",
            redraw.drawn(true, false, sizeKnown = false),
        )
        assertEquals(5, completed)
        assertFalse(redraw.pending)
    }

    @Test
    fun afterAResizeFramesDrawWholeUntilOneLandsInABufferOfTheNewSize() {
        // On a Pixel 5, the frame after a resize still gets a buffer of the old size.
        val resize = TerminalGlResize(limit = 3)
        assertFalse("no resize, nothing to redraw", resize.whole)
        assertFalse(resize.drawn(fits = false))
        resize.changed()
        assertTrue(resize.whole)
        assertTrue("the old size's buffer: another frame follows", resize.drawn(fits = false))
        assertTrue(resize.whole)
        assertFalse("the new size's buffer: done", resize.drawn(fits = true))
        assertFalse(resize.whole)
        // Where EGL can't tell a buffer's size: a few whole frames, and no more.
        resize.changed()
        assertTrue(resize.drawn(fits = false))
        assertTrue(resize.drawn(fits = false))
        assertFalse(resize.drawn(fits = false))
        assertFalse(resize.whole)
        // A second resize meanwhile starts over.
        resize.changed()
        assertTrue(resize.drawn(fits = false))
        resize.changed()
        assertTrue(resize.drawn(fits = false))
        assertTrue(resize.drawn(fits = false))
        assertFalse(resize.drawn(fits = false))
    }

    @Test
    fun aScrollBuildsOnlyTheRowItExposesAndMovesTheRest() {
        val tile = TerminalGlTileForTesting()
        tile.show(tile.rows("alpha", "bravo", "charlie", "delta", "echo"))
        assertTrue("the first frame lays every slot out", tile.rebuilt())
        assertEquals((0..4).toSet(), tile.uploads())
        val slots = tile.slotOfRow()
        val glyphs = tile.rasterized

        tile.show(tile.rows("bravo", "charlie", "delta", "echo", "foxtrot"))
        assertFalse(tile.rebuilt())
        assertEquals(
            "only the exposed row builds, into the slot the scrolled-off row left",
            setOf(slots[0]),
            tile.uploads(),
        )
        assertEquals("moved rows keep their slots", slots.drop(1) + slots[0], tile.slotOfRow())
        assertEquals("every row shows something new", (0..4).toSet(), tile.damagedRows())
        assertEquals("only foxtrot's new letters, f and x, rasterise", glyphs + 2, tile.rasterized)
        tile.assertConsistent("after a scroll")

        tile.show(tile.rows("bravo", "charlie", "delta", "echo", "foxtrot"))
        assertEquals("an unchanged frame builds nothing", emptySet<Int>(), tile.uploads())
        assertEquals("and redraws nothing", emptySet<Int>(), tile.damagedRows())

        tile.show(tile.rows("bravo", "charlie", "golf", "echo", "foxtrot"))
        assertEquals(
            "a changed row builds only its own slot",
            setOf(tile.slotOfRow()[2]),
            tile.uploads(),
        )
        assertEquals(setOf(2), tile.damagedRows())
        tile.assertConsistent("after an edit")

        tile.show(tile.rows("echo", "foxtrot", "bravo", "charlie", "golf"))
        assertEquals(
            "rows reordered by a region scroll build nothing",
            emptySet<Int>(),
            tile.uploads(),
        )
        tile.assertConsistent("after a reorder")
    }

    @Test
    fun rowsSharingOneCellsObjectEachGetTheirOwnSlot() {
        val tile = TerminalGlTileForTesting()
        tile.show(tile.rows("blank", "blank", "text"))
        assertEquals("both blank rows build a slot", setOf(0, 1, 2), tile.uploads())
        tile.assertConsistent("two rows share cells")
        tile.show(tile.rows("text", "blank", "blank"))
        assertEquals("the shared cells keep both their slots", emptySet<Int>(), tile.uploads())
        tile.assertConsistent("the shared rows moved")
        tile.show(tile.rows("blank", "blank", "blank"))
        assertEquals("a third copy builds one more", 1, tile.uploads().size)
        tile.assertConsistent("three rows share cells")
        // The first slot holding blank stays with its row, so row 0 takes the next one.
        val other = TerminalGlTileForTesting()
        other.show(other.rows("text", "blank", "blank"))
        other.show(other.rows("blank", "blank", "text"))
        assertEquals(
            "a copy finds the next slot holding the same cells",
            emptySet<Int>(),
            other.uploads(),
        )
        other.assertConsistent("a copy took the next slot")
    }

    @Test
    fun aNewSizeLaysEverySlotOutAgain() {
        val tile = TerminalGlTileForTesting()
        tile.show(tile.rows("one", "two"))
        tile.show(tile.rows("one", "two"), columns = 5)
        assertTrue("new columns", tile.rebuilt())
        assertEquals(setOf(0, 1), tile.uploads())
        assertEquals(setOf(0, 1), tile.damagedRows())
        tile.show(tile.rows("one", "two", "three"), columns = 5)
        assertTrue("new rows", tile.rebuilt())
        assertEquals(setOf(0, 1, 2), tile.uploads())
        tile.assertConsistent("after resizes")
    }

    @Test
    fun seededFramesAlwaysDrawWhatAFreshBuildDraws() {
        for (seed in 1..20) {
            val random = Random(seed)
            val tile = TerminalGlTileForTesting()
            var next = 0
            fun fresh() = "row${next++}"
            var rows = MutableList(8) { fresh() }
            tile.show(rows.map { tile.cells(it) }, columns = 8)
            repeat(60) { step ->
                val before = rows.toList()
                when (random.nextInt(6)) {
                    0 -> rows = (rows.drop(1) + fresh()).toMutableList()
                    1 -> rows = (listOf(fresh()) + rows.dropLast(1)).toMutableList()
                    2 -> rows[random.nextInt(rows.size)] = fresh()
                    3 -> rows[random.nextInt(rows.size)] = rows[random.nextInt(rows.size)]
                    4 -> {
                        // A scroll region: rows top..bottom move up by one.
                        val top = random.nextInt(rows.size - 1)
                        val bottom = random.nextInt(top + 1, rows.size)
                        for (row in top until bottom) rows[row] = rows[row + 1]
                        rows[bottom] = fresh()
                    }
                    else -> rows.shuffle(random)
                }
                tile.show(rows.map { tile.cells(it) }, columns = 8)
                tile.assertConsistent("seed $seed, step $step")
                val changed = rows.indices.filter { rows[it] != before[it] }.toSet()
                assertEquals(
                    "seed $seed, step $step: exactly the changed rows redraw",
                    changed,
                    tile.damagedRows(),
                )
                assertTrue(
                    "seed $seed, step $step: builds no more rows than are new",
                    tile.uploads().size <=
                        rows.count { it !in before } + rows.size - rows.toSet().size,
                )
            }
        }
    }

    @Test
    fun cellsBecomeBackgroundAndGlyphInstancesAtTheirColumns() {
        val tile = TerminalGlTileForTesting(cellWidth = 10f, cellHeight = 20f, pad = 2)
        val red = 0xFFFF0000.toInt()
        val blue = 0xFF0000FF.toInt()
        tile.show(
            listOf(
                tile.cells("plain", "a ", foreground = red, background = blue, flags = 0),
                tile.cells("default", "c", foreground = red, flags = DEFAULT_BACKGROUND),
                tile.cells(
                    "reverse",
                    "d",
                    foreground = red,
                    background = blue,
                    flags = 32 or DEFAULT_BACKGROUND,
                ),
                tile.cells("wide", "\u4e2de", wide = setOf("\u4e2d"), flags = 0),
                tile.cells("nothing", "${TerminalGlTileForTesting.INKLESS}\uD83D\uDE00"),
            ),
            columns = 3,
        )
        fun at(data: FloatArray, col: Int) =
            data.copyOfRange(col * FLOATS, col * FLOATS + FLOATS).toList()

        val (background, glyphs) = tile.instances(0)
        assertEquals(
            "a blue cell's background",
            listOf(0f, 0f, 10f, 20f, 0f, 0f, 0f, 0f, 0f, 0f, 1f, 1f),
            at(background, 0),
        )
        val a = at(glyphs, 0)
        assertEquals(
            "its glyph's quad spans its ink, the padding outside the cell",
            listOf(-2f, -2f, 14f, 24f),
            a.take(4),
        )
        assertEquals(
            "texels as wide and tall as the quad",
            listOf(a[6] - a[4], a[7] - a[5]),
            listOf(14f, 24f),
        )
        assertEquals("tinted red", listOf(1f, 0f, 0f, 1f), a.takeLast(4))
        assertEquals("a space has no glyph", List(FLOATS) { 0f }, at(glyphs, 1))
        assertEquals("the space's own background", 20f, at(background, 1)[3])
        assertEquals(
            "columns past the row's cells stay empty",
            List(FLOATS) { 0f },
            at(background, 2),
        )

        assertEquals(
            "the default background is the tile's own, drawn by nobody here",
            List(FLOATS) { 0f },
            at(tile.instances(1).first, 0),
        )
        val (reverseBackground, reverseGlyphs) = tile.instances(2)
        assertEquals(
            "reverse paints the foreground behind",
            listOf(1f, 0f, 0f, 1f),
            at(reverseBackground, 0).takeLast(4),
        )
        assertEquals(
            "and the background in front",
            listOf(0f, 0f, 1f, 1f),
            at(reverseGlyphs, 0).takeLast(4),
        )

        val (wideBackground, wideGlyphs) = tile.instances(3)
        assertEquals("a wide cell's background spans two columns", 20f, at(wideBackground, 0)[2])
        assertEquals("and its glyph two cells of ink", 24f, at(wideGlyphs, 0)[2])
        assertEquals("its second column is part of it", List(FLOATS) { 0f }, at(wideBackground, 1))
        assertEquals("the next cell starts after it", 20f, at(wideGlyphs, 2)[0] + 2f)

        val (_, other) = tile.instances(4)
        assertEquals("a glyph without ink draws nothing", List(FLOATS) { 0f }, at(other, 0))
        assertEquals("an emoji keeps its own colors", -1f, at(other, 1)[11])
    }

    @Test
    fun glyphsScaleToLayoutPixelsWhenRasterisedAtDevicePixels() {
        val tile = TerminalGlTileForTesting(cellWidth = 10f, cellHeight = 20f, scale = 2f, pad = 2)
        tile.show(listOf(tile.cells("x")))
        val glyph = tile.instances(0).second.copyOfRange(0, 4).toList()
        assertEquals(
            "a 24x44 raster draws at half size, its padding a pixel",
            listOf(-1f, -1f, 12f, 22f),
            glyph,
        )
    }

    @Test
    fun aFractionalCellsGlyphsRasteriseOncePerQuarterPixelTheyFallOn() {
        // 9.6-pixel cells start 0, .6, .2, .8 and .4 of a pixel in: quarters 0, 2, 1, 3 and 2, as
        // Skia rounds them.
        val tile = TerminalGlTileForTesting(cellWidth = 9.6f, cellHeight = 20f, pad = 2)
        tile.show(listOf(tile.cells("aaaaa")), columns = 5)
        assertEquals("one raster per quarter", listOf(0, 2, 1, 3), tile.phases)
        val glyphs = tile.instances(0).second
        assertEquals(
            "each quad on the whole pixel left of its cell, its padding outside",
            listOf(-2f, 7f, 17f, 26f, 36f),
            (0 until 5).map { glyphs[it * FLOATS] },
        )
        // .9 of a pixel in rounds up to the next pixel's quarter 0.
        val carried = TerminalGlTileForTesting(cellWidth = 9.9f, cellHeight = 20f, pad = 2)
        carried.show(listOf(carried.cells("aa")), columns = 2)
        assertEquals("both at quarter 0", listOf(0), carried.phases)
        assertEquals(
            "the second on the pixel after its cell's start",
            listOf(-2f, 8f),
            (0 until 2).map { carried.instances(0).second[it * FLOATS] },
        )
        // A cluster of several code points is keyed by its text, its quarter with it.
        val clusters = TerminalGlTileForTesting(cellWidth = 9.6f, cellHeight = 20f, pad = 2)
        clusters.show(
            listOf(clusters.cells("accents", clusters = List(5) { "e\u0301" })),
            columns = 5,
        )
        assertEquals("clusters rasterise once per quarter too", listOf(0, 2, 1, 3), clusters.phases)
    }

    @Test
    fun aGlyphMadeAtOneScaleSitsOnTheBaselineOfTheScaleItIsShownAt() {
        // Sizes a quarter pixel apart share rasters, so a glyph made at 1× shows at 1.005× too. Its
        // baseline (15.45) rounds to 15 at 1× but 16 at 1.005×: the raster's own baseline row goes
        // there.
        val tile =
            TerminalGlTileForTesting(cellWidth = 10f, cellHeight = 20f, pad = 2, baseline = 15.45f)
        tile.show(listOf(tile.cells("x")))
        tile.scale = 1.005f
        tile.show(listOf(tile.cells("x")))
        assertEquals("one raster for both", 1, tile.rasterized)
        val top = kotlin.math.floor(tile.instances(0).second[1] * 1.005f + 0.5f + 1f / 1024).toInt()
        assertEquals(
            "its baseline row (2 + 15 below its top) on the shown baseline",
            16,
            top + 2 + 15,
        )
    }

    @Test
    fun theAtlasRasterisesEachGlyphOnceAndPacksThemOnShelves() {
        val tile =
            TerminalGlTileForTesting(cellWidth = 10f, cellHeight = 20f, atlasSize = 64, pad = 2)
        tile.show(
            listOf(
                tile.cells("aaaa"),
                tile.cells("bold", "a", flags = 1),
                tile.cells("italic", "a", flags = 8),
            ),
            columns = 4,
        )
        assertEquals("one plain a, one bold, one italic", 3, tile.rasterized)
        assertEquals(
            "rasters 14x24 sit a texel apart",
            listOf("0,0 14x24", "15,0 14x24", "30,0 14x24"),
            tile.takeAtlasUploads(),
        )

        tile.show(listOf(tile.cells("bcde"), tile.cells("bold"), tile.cells("italic")), columns = 4)
        assertEquals(
            "a full shelf starts another under the tallest",
            listOf("45,0 14x24", "0,25 14x24", "15,25 14x24", "30,25 14x24"),
            tile.takeAtlasUploads(),
        )

        tile.show(
            listOf(
                tile.cells("combined", clusters = listOf("e\u0301", "e\u0301")),
                tile.cells("bold"),
                tile.cells("italic"),
            ),
            columns = 4,
        )
        assertEquals("a cluster rasterises once, looked up by its text", 8, tile.rasterized)
        tile.takeAtlasUploads()
        assertEquals(0, tile.atlasGeneration)
        assertFalse("the same columns keep the slots", tile.rebuilt())

        tile.show(listOf(tile.cells("fghi"), tile.cells("bold"), tile.cells("italic")), columns = 4)
        assertEquals("a glyph that no longer fits starts the atlas again", 1, tile.atlasGeneration)
        assertTrue("and the tile builds every row against it", tile.rebuilt())
        assertEquals("uploading only this frame's glyphs", 6, tile.takeAtlasUploads().size)
        tile.assertConsistent("after the atlas started again")

        tile.show(
            listOf(tile.cells("combined"), tile.cells("bold"), tile.cells("italic")),
            columns = 4,
        )
        assertEquals(
            "the cluster the clear dropped rasterises again",
            listOf("30,25 14x24"),
            tile.takeAtlasUploads(),
        )
    }

    @Test
    fun inklessAndOversizedGlyphsDrawNothingAndRasteriseOnce() {
        val tile = TerminalGlTileForTesting(cellWidth = 10f, cellHeight = 20f, atlasSize = 16)
        val inkless = TerminalGlTileForTesting.INKLESS.toString()
        tile.show(listOf(tile.cells("big", "x"), tile.cells("none", inkless + inkless)))
        tile.show(listOf(tile.cells("big"), tile.cells("none")), columns = 3)
        assertEquals(
            "each looked up once, though the second frame built every row again",
            2,
            tile.rasterized,
        )
        assertEquals(emptyList<String>(), tile.takeAtlasUploads())
        assertEquals(List(FLOATS * 3) { 0f }, tile.instances(0).second.toList())
    }

    @Test
    fun aFrameWhoseGlyphsOutgrowTheAtlasClearsItOnceAndLeavesTheRestOut() {
        // Room for two 14x24 glyphs: a and b fill it, c clears it, the rebuild has room for a but
        // not b.
        val tile =
            TerminalGlTileForTesting(cellWidth = 10f, cellHeight = 20f, atlasSize = 32, pad = 2)
        tile.show(listOf(tile.cells("abc")))
        assertEquals("cleared once", 1, tile.atlasGeneration)
        val glyphs = tile.instances(0).second
        fun texel(col: Int) = glyphs[col * FLOATS + 4] to glyphs[col * FLOATS + 5]
        assertEquals("c, placed after the clear", 0f to 0f, texel(2))
        assertEquals("a, placed again beside it", 15f to 0f, texel(0))
        assertEquals(
            "b is left out rather than clearing again",
            List(FLOATS) { 0f },
            glyphs.copyOfRange(FLOATS, 2 * FLOATS).toList(),
        )
        val rasterized = tile.rasterized
        repeat(3) { tile.show(listOf(tile.cells("abc"))) }
        assertEquals("unchanged frames neither clear", 1, tile.atlasGeneration)
        assertEquals("nor rebuild", emptySet<Int>(), tile.uploads())
        assertEquals("nor rasterise", rasterized, tile.rasterized)
    }

    @Test
    fun aDecorationThatClearsTheAtlasIsHeldAfterTheClear() {
        // Room for two 14x24 glyphs on a shelf: the decoration after them clears the atlas.
        val tile =
            TerminalGlTileForTesting(cellWidth = 10f, cellHeight = 20f, atlasSize = 32, pad = 2)
        tile.show(
            listOf(tile.cells("xy"), tile.cells("zz", flags = DEFAULT_BACKGROUND or (1 shl 1))),
        )
        assertEquals("cleared once", 1, tile.atlasGeneration)
        assertEquals(
            "the second underlined cell finds the decoration placed after the clear",
            1,
            tile.decorationsRasterized,
        )
    }

    @Test
    fun eachFrameMayClearTheAtlasOnceAgain() {
        // Room for two 14x24 glyphs: each frame's new pair clears it.
        val tile =
            TerminalGlTileForTesting(cellWidth = 10f, cellHeight = 20f, atlasSize = 32, pad = 2)
        for ((frame, text) in listOf("ab", "cd", "ef").withIndex()) {
            tile.show(listOf(tile.cells(text)))
            assertEquals("$text: one clear a frame", frame, tile.atlasGeneration)
            val glyphs = tile.instances(0).second
            assertEquals(
                "$text: both glyphs drawn, side by side",
                listOf(0f, 15f),
                listOf(glyphs[4], glyphs[FLOATS + 4]),
            )
        }
    }

    @Test
    fun aGlyphLeftOutOfAFrameRasterisesOnceThatFrame() {
        // Room for two 14x24 glyphs: c clears the atlas, d joins it, and a and b are left out.
        val tile =
            TerminalGlTileForTesting(cellWidth = 10f, cellHeight = 20f, atlasSize = 32, pad = 2)
        tile.show(listOf(tile.cells("abcdbbbbbb")))
        assertEquals(
            "a, b, c, d, then b and a once more each, however many cells use them",
            6,
            tile.rasterized,
        )
        val glyphs = tile.instances(0).second
        assertEquals(
            "c and d drawn",
            listOf(0f, 15f),
            listOf(glyphs[2 * FLOATS + 4], glyphs[3 * FLOATS + 4]),
        )
        assertEquals(
            "a and b left out",
            List(2 * FLOATS) { 0f },
            glyphs.copyOfRange(0, 2 * FLOATS).toList(),
        )
    }

    @Test
    fun tilesSharingAnAtlasAllRebuildWhenALaterOneClearsIt() {
        // Room for eight 14x24 glyphs: abcd and efgh fill it, ijkl clears it and abcd must follow.
        val tiles =
            TerminalGlTileForTesting(
                cellWidth = 10f,
                cellHeight = 20f,
                atlasSize = 64,
                pad = 2,
                tiles = 2,
            )
        tiles.showAll(listOf(tiles.cells("abcd")), listOf(tiles.cells("efgh")))
        assertEquals(0, tiles.atlasGeneration)
        tiles.showAll(listOf(tiles.cells("abcd")), listOf(tiles.cells("ijkl")))
        assertEquals(1, tiles.atlasGeneration)
        assertTrue("the first tile, updated before the clear, builds again", tiles.rebuilt(0))
        assertEquals(emptyList<Int>(), tiles.rowsUnlikeAFreshBuild(0))
        assertEquals(emptyList<Int>(), tiles.rowsUnlikeAFreshBuild(1))
        assertEquals("both tiles' glyphs, and nothing else", 8, tiles.takeAtlasUploads().size)
    }

    @Test
    fun aResetOrReplacedAtlasRebuildsTheTile() {
        val tile = TerminalGlTileForTesting()
        tile.show(tile.rows("one", "two"))
        val rasterized = tile.rasterized
        tile.replaceAtlas()
        tile.show(tile.rows("one", "two"))
        assertTrue("a new atlas rebuilds, though it starts at the same generation", tile.rebuilt())
        assertEquals(setOf(0, 1), tile.uploads())
        assertEquals("rasterising every glyph again", 2 * rasterized, tile.rasterized)
        tile.assertConsistent("after a new atlas")
        tile.resetAtlas()
        tile.show(tile.rows("one", "two"))
        assertTrue("so does a reset, as when the surface goes", tile.rebuilt())
        assertEquals(3 * rasterized, tile.rasterized)
        tile.assertConsistent("after a reset")
    }

    @Test
    fun rowsSwappingSlotsWithTheSameCellsRedrawNothing() {
        val tile = TerminalGlTileForTesting()
        tile.show(tile.rows("a", "b"))
        tile.show(tile.rows("b", "b"))
        assertEquals(setOf(0), tile.damagedRows())
        val slots = tile.slotOfRow()
        tile.show(tile.rows("b", "b"))
        assertEquals("an unchanged frame keeps every slot", slots, tile.slotOfRow())
        assertEquals("and redraws nothing", emptySet<Int>(), tile.damagedRows())
        assertEquals(emptySet<Int>(), tile.uploads())
        tile.show(tile.rows("b", "a"))
        assertEquals("only the row whose cells changed", setOf(1), tile.damagedRows())
        tile.assertConsistent("after duplicates")
    }

    @Test
    fun newMetricsLayEverySlotOutWithGlyphsOfTheNewSize() {
        val tile = TerminalGlTileForTesting(cellWidth = 10f, cellHeight = 20f, pad = 2)
        tile.show(listOf(tile.cells("x")))
        assertEquals("ink reaches the padding above and below", 2, tile.atlasVerticalOverflow)
        tile.scale = 2f
        tile.show(listOf(tile.cells("x")))
        assertTrue(tile.rebuilt())
        assertEquals(
            "the glyph at both sizes",
            listOf("0,0 14x24", "15,0 24x44"),
            tile.takeAtlasUploads(),
        )
        tile.assertConsistent("at the new scale")
        tile.resetAtlas()
        assertEquals(0, tile.atlasVerticalOverflow)
    }

    @Test
    fun imagePlaceholdersDrawTheirBackgroundButNoGlyph() {
        val tile = TerminalGlTileForTesting()
        tile.show(
            listOf(
                tile.cells(
                    "image",
                    clusters = listOf("\uDBFB\uDEEE\u0305"),
                    background = 0xFF00FF00.toInt(),
                    flags = 0,
                ),
            ),
        )
        assertEquals("never rasterised", 0, tile.rasterized)
        val (background, glyphs) = tile.instances(0)
        assertEquals(1f, background[9])
        assertEquals(List(FLOATS) { 0f }, glyphs.toList())
    }

    @Test
    fun decorationsSpanExactlyTheirCellsInTheirColors() {
        // A fractional cell, whose decoration rasterises 10 pixels wide.
        val tile = TerminalGlTileForTesting(cellWidth = 9.6f, cellHeight = 20f)
        val red = 0xFFFF0000.toInt()
        tile.show(
            listOf(
                tile.cells(
                    "single",
                    "a b",
                    foreground = red,
                    flags = DEFAULT_BACKGROUND or (1 shl 1),
                ),
                tile.cells("plain", "ab"),
                tile.cells("strike", "s", flags = DEFAULT_BACKGROUND or 128 or (2 shl 1)),
                tile.cells("curly", "c", flags = DEFAULT_BACKGROUND or (3 shl 1)),
                tile.cells("link", "url"),
            ),
            columns = 3,
            links = setOf(4),
        )
        fun at(row: Int, col: Int) =
            tile.decorations(row).copyOfRange(col * FLOATS, col * FLOATS + FLOATS).toList()
        assertEquals(
            "over exactly its cell, so neighbours' lines join",
            listOf(0f, 0f, 9.6f, 20f),
            at(0, 0).take(4),
        )
        assertEquals("tinted with the cell's color", listOf(1f, 0f, 0f, 1f), at(0, 0).takeLast(4))
        assertEquals(
            "an underlined space is underlined too",
            listOf(9.6f, 0f, 9.6f, 20f),
            at(0, 1).take(4),
        )
        assertEquals("plain cells have none", List(3 * FLOATS) { 0f }, tile.decorations(1).toList())
        assertEquals(
            "double with strikethrough, curly",
            listOf(20f, 20f),
            listOf(at(2, 0)[3], at(3, 0)[3]),
        )
        assertEquals(
            "a link is underlined without an underline attribute",
            listOf(20f, 20f, 20f),
            (0..2).map { at(4, it)[3] },
        )
        assertEquals(
            "each kind rasterises once: single, double and strike, curly, link",
            4,
            tile.decorationsRasterized,
        )
        tile.assertConsistent("with decorations")
    }

    @Test
    fun decorationsCoverWideCellsTakeReversedColorsAndUnderlineFoundLinks() {
        val tile = TerminalGlTileForTesting()
        tile.show(tile.rows("plain"))
        assertFalse("a tile without decorations skips their lane", tile.decorated())
        val red = 0xFFFF0000.toInt()
        val blue = 0xFF0000FF.toInt()
        tile.show(
            listOf(
                tile.cells(
                    "wide",
                    clusters = listOf("\u4e2d", "x"),
                    wide = setOf("\u4e2d"),
                    flags = DEFAULT_BACKGROUND or (1 shl 1),
                ),
                tile.cells(
                    "reversed",
                    "r",
                    foreground = red,
                    background = blue,
                    flags = 32 or (1 shl 1),
                ),
            ),
            columns = 3,
        )
        assertTrue(tile.decorated())
        fun at(row: Int, col: Int) =
            tile.decorations(row).copyOfRange(col * FLOATS, col * FLOATS + FLOATS).toList()
        assertEquals(
            "a wide cell's line spans both its columns",
            listOf(0f, 20f),
            listOf(at(0, 0)[0], at(0, 0)[2]),
        )
        assertEquals("then the next cell's", listOf(20f, 10f), listOf(at(0, 2)[0], at(0, 2)[2]))
        assertEquals(
            "reversed, in the background color, as its glyph",
            listOf(0f, 0f, 1f, 1f),
            at(1, 0).takeLast(4),
        )
        tile.autoDetectUrls = true
        tile.show(listOf(tile.cells("found", "go https://example.com")), columns = 22)
        assertEquals(
            "only the found link's cells are underlined",
            (3 until 22).toList(),
            (0 until 22).filter { at(0, it)[2] != 0f },
        )
        tile.assertConsistent("found links")
    }

    @Test
    fun boxCellsSpanExactlyTheirCellsAndShareRastersWhereTheirPatternsFallAlike() {
        val tile = TerminalGlTileForTesting()
        tile.show(listOf(tile.cells("line", "\u2500".repeat(6))))
        fun at(col: Int) =
            tile.instances(0).second.copyOfRange(col * FLOATS, col * FLOATS + FLOATS).toList()
        assertEquals(
            "over exactly its cell, so neighbours join",
            listOf(30f, 0f, 10f, 20f),
            at(3).take(4),
        )
        assertEquals("a line's cells share one raster", 1, tile.boxesRasterized)
        // Three dashes a cell repeat every round(10 / 3) = 3 pixels: the cells at 0 to 50, 10
        // pixels apart, fall at phases 0, 1, and 2.
        tile.show(listOf(tile.cells("dashes", "\u2504".repeat(6))))
        assertEquals("dashes rasterise once a phase", 1 + 3, tile.boxesRasterized)
        // The second line cell joins the dashes beside it, in their pattern: at 10, phase 1.
        tile.show(listOf(tile.cells("line and dashes", "\u2500\u2500\u2504\u2504")))
        assertEquals(
            "only the line cell joining the dashes is new",
            1 + 3 + 1,
            tile.boxesRasterized,
        )
        // Dashes beside a vertical line, where it has no arm, change nothing: it shares the plain
        // raster.
        tile.show(listOf(tile.cells("vertical", "\u2502")))
        tile.show(listOf(tile.cells("dashes beside a line", "\u2504\u2502\u2504")))
        assertEquals(
            "the line beside the dashes is the plain line",
            1 + 3 + 1 + 1,
            tile.boxesRasterized,
        )
        tile.assertConsistent("with box cells")
    }

    @Test
    fun neighbouringCellsMeetToTheBit() {
        // An edge computed two ways can round apart and leave a pixel's seam through a line of
        // boxes.
        for (cellWidth in listOf(7.3f, 9.6f, 10.1f, 13.37f, 17.9f)) {
            val tile = TerminalGlTileForTesting(cellWidth = cellWidth)
            val text = "\u2500".repeat(150)
            tile.show(listOf(tile.cells("line $cellWidth", text, flags = 32)), columns = 150)
            val (backgrounds, glyphs) = tile.instances(0)
            for (lane in listOf(backgrounds, glyphs)) for (col in 0 until 149) {
                val at = col * FLOATS
                assertEquals(
                    "$cellWidth: column $col ends where ${col + 1} starts",
                    lane[at + FLOATS],
                    lane[at] + lane[at + 2],
                    0f,
                )
            }
        }
    }

    @Test
    fun aBoxRowBuildsAgainWhenAVerticalDashJoinsItOrLeaves() {
        val tile = TerminalGlTileForTesting()
        val box = tile.cells("box", "\u2502x\u2502")
        tile.show(listOf(tile.cells("abc"), box, tile.cells("def")))
        tile.show(listOf(tile.cells("ghi"), box, tile.cells("def")))
        assertEquals("text above a box row changes only its own row", setOf(0), tile.damagedRows())
        tile.show(listOf(tile.cells("dash", "\u2506hi"), box, tile.cells("def")))
        assertEquals(
            "a vertical dash above joins the box row, which builds again",
            setOf(0, 1),
            tile.damagedRows(),
        )
        assertEquals(2, tile.uploads().size)
        tile.assertConsistent("a dash joins")
        tile.show(listOf(tile.cells("ghi"), box, tile.cells("dash")))
        assertEquals("one leaving above and one joining below", setOf(0, 1, 2), tile.damagedRows())
        tile.assertConsistent("dashes move")
        tile.show(listOf(tile.cells("ghi"), box, tile.cells("def")))
        assertEquals("the dash below leaves", setOf(1, 2), tile.damagedRows())
        tile.assertConsistent("dashes leave")
    }

    @Test
    fun aBoxRowTakingASlotWithOtherJoinsRepaints() {
        // A round corner turns square beside any dash, even where it has no arm, so it joins the
        // dash
        // above without being tied to its row. The lower one joins it once the dash moves down: it
        // takes
        // the slot the upper one built under the dash, without building, and must still redraw.
        val tile = TerminalGlTileForTesting()
        val box = tile.cells("corner", "\u256d")
        tile.show(listOf(tile.cells("dash", "\u2506"), box, tile.cells("p"), box))
        tile.show(listOf(tile.cells("p"), box, tile.cells("dash", "\u2506"), box))
        assertEquals((0..3).toSet(), tile.damagedRows())
        tile.assertConsistent("after the dash moved")
    }

    @Test
    fun shadingAndVerticalDashesDrawOnlyAtTheRowTheyWereBuiltFor() {
        // Their patterns line up down the screen from the terminal's top, so a scroll builds them
        // again;
        // other box rows move as text rows do.
        val tile = TerminalGlTileForTesting()
        tile.show(
            tile.rows("\u2591\u2592", "\u2506\u250a", "\u2504\u2500", "\u2502 \u2502", "text"),
        )
        val slots = tile.slotOfRow()
        tile.show(
            tile.rows("\u2506\u250a", "\u2504\u2500", "\u2502 \u2502", "text", "\u2591\u2592"),
        )
        assertEquals(
            "the shading and the vertical dashes build again; the rest move",
            setOf(slots[0], slots[1]),
            tile.uploads(),
        )
        tile.assertConsistent("after a rotation")
    }

    @Test
    fun seededFramesOfBoxRowsDrawWhatAFreshBuildDraws() {
        val pool =
            listOf(
                "\u2502 \u2502",
                "\u2506\u2506",
                "\u2591\u2591",
                "\u2504\u2500",
                "ab",
                "\u250c\u2510",
                "\u254e\u2502",
            )
        for (seed in 1..20) {
            val random = Random(seed)
            val tile = TerminalGlTileForTesting()
            var rows = MutableList(6) { pool.random(random) }
            tile.show(rows.map { tile.cells(it) }, columns = 3)
            repeat(40) { step ->
                val before = rows.toList()
                when (random.nextInt(3)) {
                    0 -> rows = (rows.drop(1) + pool.random(random)).toMutableList()
                    1 -> rows[random.nextInt(rows.size)] = pool.random(random)
                    else -> rows.shuffle(random)
                }
                tile.show(rows.map { tile.cells(it) }, columns = 3)
                tile.assertConsistent("seed $seed, step $step")
                val changed = rows.indices.filter { rows[it] != before[it] }.toSet()
                assertTrue(
                    "seed $seed, step $step: every changed row redraws",
                    tile.damagedRows().containsAll(changed),
                )
            }
        }
    }

    @Test
    fun shapedRowsLayCellsOutInVisualOrderAndBuildAgainWithANewLayout() {
        val tile = TerminalGlTileForTesting()
        tile.show(tile.rows("cba", "abc"))
        tile.shape("abc", intArrayOf(2, 1, 0))
        tile.show(tile.rows("cba", "abc"))
        // Each glyph's atlas texel tells which character an instance draws.
        fun glyphs(row: Int) = (0..2).map { tile.instances(row).second[it * FLOATS + 4] }
        assertEquals("right to left, abc shows as cba", glyphs(0), glyphs(1))
        assertEquals(
            "a new layout over the same cells builds the row again",
            1,
            tile.uploads().size,
        )
        assertEquals(setOf(1), tile.damagedRows())
        tile.show(tile.rows("cba", "abc"))
        assertEquals("the same layout keeps its slot", emptySet<Int>(), tile.uploads())
        tile.show(tile.rows("abc", "cba"))
        assertEquals(
            "its cells keep their layout at another row, with no build",
            emptySet<Int>(),
            tile.uploads(),
        )
        tile.assertConsistent("shaped rows")
        // A shaped history line wider than the tile shows the cells whose visual columns fall in
        // it.
        tile.shape("abcdef", intArrayOf(5, 4, 3, 2, 1, 0))
        tile.show(tile.rows("abcdef", "fed"), columns = 3)
        assertEquals(
            "the last three cells, right to left, fill the three columns",
            glyphs(1),
            glyphs(0),
        )
        tile.assertConsistent("a wide shaped line")
    }

    @Test
    fun aLinkOverUnchangedCellsRepaintsItsRow() {
        val tile = TerminalGlTileForTesting()
        tile.show(tile.rows("plain", "text"))
        tile.show(tile.rows("plain", "text"), links = setOf(1))
        assertEquals("the same cells, now a link", setOf(1), tile.damagedRows())
        assertEquals(1, tile.uploads().size)
        assertEquals("underlined", 1f, tile.decorations(1)[11])
        tile.show(tile.rows("plain", "text"), links = setOf(1))
        assertEquals("the same link again changes nothing", emptySet<Int>(), tile.damagedRows())
        tile.show(tile.rows("plain", "text"))
        assertEquals(setOf(1), tile.damagedRows())
        assertEquals(0f, tile.decorations(1)[11])
        tile.autoDetectUrls = true
        tile.show(tile.rows("plain", "text"))
        assertTrue("finding plain-text links lays every slot out again", tile.rebuilt())
        tile.assertConsistent("after links")
    }

    @Test
    fun aLinkMovingBetweenRowsOfTheSameCellsRepaintsBoth() {
        // A row can take another's slot, links and all, without building one.
        val tile = TerminalGlTileForTesting()
        tile.show(tile.rows("same", "same"), links = setOf(0))
        tile.show(tile.rows("same", "same"), links = setOf(1))
        assertEquals(
            "only the new link builds; the other row takes the plain slot",
            1,
            tile.uploads().size,
        )
        assertEquals(
            "the row that lost its link and the one that gained it",
            setOf(0, 1),
            tile.damagedRows(),
        )
        tile.assertConsistent("after the link moved")
    }

    @Test
    fun theCursorBlinksAfterEachSnapshotThenHoldsSolid() {
        // The cursor blinks in 500 ms periods, 30 toggles after each snapshot.
        assertEquals(500L, TerminalGlCursorBlink.PERIOD_MS)
        val blink = TerminalGlCursorBlink()
        assertFalse("visible, not blinking: it just shows", blink.observe(true, false, 1))
        assertTrue(blink.shown)
        assertFalse(blink.running)
        assertFalse("a non-blinking cursor ignores snapshots", blink.observe(true, false, 2))
        assertTrue("blinking starts the periods", blink.observe(true, true, 3))
        blink.tick()
        assertFalse("off after one", blink.shown)
        blink.tick()
        assertTrue("on after two", blink.shown)
        assertTrue("each snapshot starts it again, shown", blink.observe(true, true, 4))
        assertTrue(blink.shown)
        var ticks = 0
        while (blink.running) {
            blink.tick()
            ticks++
        }
        assertEquals("30 periods, then it holds solid", 30, ticks)
        assertTrue(blink.shown)
        assertFalse("the same snapshot doesn't start it again", blink.observe(true, true, 4))
        assertFalse(blink.running)
    }

    @Test
    fun aHiddenOrUnfocusedCursorStopsBlinkingAndShowsAsItShould() {
        val blink = TerminalGlCursorBlink()
        blink.observe(true, true, 1)
        blink.tick()
        assertFalse(blink.shown)
        assertFalse("hidden by a program, it stops", blink.observe(false, true, 2))
        assertFalse(blink.running)
        assertFalse(blink.shown)
        assertFalse("and stays stopped through the program's output", blink.observe(false, true, 3))
        assertFalse(blink.running)
        assertTrue("shown again, it blinks again", blink.observe(true, true, 4))
        blink.tick()
        assertFalse("off when focus leaves", blink.shown)
        assertFalse(blink.observe(true, false, 5))
        assertFalse("then it stops", blink.running)
        assertTrue("and shows solid", blink.shown)
        blink.observe(true, true, 6)
        blink.tick()
        blink.reset()
        assertTrue("a reset shows it until the next snapshot", blink.shown)
        assertTrue("which starts it afresh", blink.observe(true, true, 6))
    }

    @Test
    fun changedRowsBecomeBandsWidenedByTheirInkAndClippedToTheTile() {
        val rows =
            BitSet().apply {
                set(1)
                set(2)
                set(5)
            }
        val out = ArrayList<IntArray>()
        TerminalGlDamage.rowRuns(rows, 6, 10f, 2f, 100f, 1.5f, intArrayOf(40, 0, 240, 200), out)
        assertEquals(
            "rows 1-2 and row 5, at origin 100 and scale 1.5, a pixel wider each way for snapping",
            listOf(listOf(40, 111, 200, 38), listOf(40, 171, 200, 23)),
            out.map { it.toList() },
        )
        out.clear()
        TerminalGlDamage.rowRuns(
            BitSet().apply { set(0) },
            6,
            10f,
            2f,
            100f,
            1.5f,
            intArrayOf(40, 105, 240, 120),
            out,
        )
        assertEquals(
            "clipped to the tile",
            listOf(listOf(40, 105, 200, 14)),
            out.map { it.toList() },
        )
        out.clear()
        TerminalGlDamage.rowRuns(
            BitSet().apply { set(9) },
            6,
            10f,
            2f,
            100f,
            1f,
            intArrayOf(0, 0, 50, 500),
            out,
        )
        assertTrue("rows past the tile's count are ignored", out.isEmpty())
        TerminalGlDamage.rowRuns(
            BitSet().apply { set(0) },
            6,
            20f,
            2f,
            100.3f,
            1f,
            intArrayOf(0, 0, 50, 500),
            out,
        )
        assertEquals(
            "a band at a fractional origin rounds outwards",
            listOf(listOf(0, 97, 50, 27)),
            out.map { it.toList() },
        )
    }

    @Test
    fun mergedDamageDrawsNothingTwice() {
        fun merge(vararg rects: List<Int>) =
            TerminalGlDamage.merge(rects.map { it.toIntArray() }).map { it.toList() }
        assertEquals(
            "touching bands of one tile join",
            listOf(listOf(0, 10, 100, 30)),
            merge(listOf(0, 10, 100, 10), listOf(0, 20, 100, 20)),
        )
        assertEquals(
            "overlapping ones too",
            listOf(listOf(0, 10, 100, 25)),
            merge(listOf(0, 10, 100, 20), listOf(0, 15, 100, 20)),
        )
        assertEquals(
            "apart, they stay two",
            listOf(listOf(0, 10, 100, 5), listOf(0, 30, 100, 5)),
            merge(listOf(0, 30, 100, 5), listOf(0, 10, 100, 5)),
        )
        assertEquals(
            "a rect inside another goes",
            listOf(listOf(0, 0, 200, 200)),
            merge(listOf(10, 10, 20, 20), listOf(0, 0, 200, 200)),
        )
        assertEquals(
            "a duplicate goes",
            listOf(listOf(5, 5, 10, 10)),
            merge(listOf(5, 5, 10, 10), listOf(5, 5, 10, 10)),
        )
        assertEquals(
            "empty rects go",
            emptyList<List<Int>>(),
            merge(listOf(5, 5, 0, 10), listOf(5, 5, 10, 0)),
        )
        val many = (0 until 17).map { listOf(it * 20, it * 20, 10, 10) }.toTypedArray()
        assertEquals(
            "more than 16 become their bounds",
            listOf(listOf(0, 0, 330, 330)),
            merge(*many),
        )
        assertEquals(
            "EGL counts y from the bottom",
            listOf(0, 160, 100, 30),
            TerminalGlDamage.toEgl(listOf(intArrayOf(0, 10, 100, 30)), 200).toList(),
        )
    }

    @Test
    fun anOlderBufferRepaintsTheFramesSinceItWasDrawn() {
        val history = TerminalGlDamageHistory(frames = 2)
        val whole = intArrayOf(0, 0, 100, 100)
        fun band(y: Int) = listOf(intArrayOf(0, y, 100, 5))
        fun region(frame: List<IntArray>, age: Int) =
            history.region(frame, age, whole).map { it[1] }
        assertEquals("unknown contents repaint everything", listOf(0), region(band(50), 0))
        assertEquals(
            "no history yet: only the previous frame's buffer is known",
            listOf(0),
            region(band(50), 2),
        )
        assertEquals(listOf(50), region(band(50), 1))
        history.record(band(10))
        history.record(band(20))
        assertEquals(
            "the last frame's buffer needs only this frame",
            listOf(50),
            region(band(50), 1),
        )
        assertEquals("one older adds the last frame's damage", listOf(20, 50), region(band(50), 2))
        assertEquals("two older adds both", listOf(10, 20, 50), region(band(50), 3))
        history.record(band(30))
        assertEquals("only two frames are kept", listOf(0), region(band(50), 4))
        history.clear()
        assertEquals(listOf(0), region(band(50), 2))
    }

    @Test
    fun edgeReachTracksOneToOneInMiddleAndReachesAllFourEdgesFromAnyOrigin() {
        val reach = TerminalGlEdgeReach(width = 400f, height = 200f, inset = 48f)
        // Starting on the left half (never crossing the viewport middle at 200) keeps the press
        // point, tracks 1:1 in the middle, and reaches 0 at the 48 px inset and 400 at 352.
        assertEquals(120f to 100f, reach.position(120f, 100f))
        assertEquals(180f to 100f, reach.position(180f, 100f))
        assertEquals(96f to 100f, reach.position(96f, 100f))
        assertEquals(48f, reach.position(72f, 100f).first, 0.01f)
        assertEquals(0f to 100f, reach.position(48f, 100f))
        assertEquals(0f to 100f, reach.position(10f, 100f))
        assertEquals(400f to 100f, reach.position(352f, 100f))
        // Vertical axis reaches top (0) and bottom (200) at the 48 px edge insets.
        assertEquals(120f to 0f, reach.position(120f, 48f))
        assertEquals(120f to 200f, reach.position(120f, 152f))

        // Starting inside the left band (x = 30 < 96) or between margin and zone (x = 60) keeps
        // zero jump, tracks 1:1 moving toward the middle, and reaches 0 at origin / 2.
        val nearLeft = TerminalGlEdgeReach(width = 400f, height = 200f, inset = 48f)
        assertEquals(30f to 30f, nearLeft.position(30f, 30f))
        assertEquals(150f to 100f, nearLeft.position(150f, 100f))
        assertEquals(15f, nearLeft.position(22.5f, 30f).first, 0.01f)
        assertEquals(0f to 0f, nearLeft.position(15f, 15f))

        val midBand = TerminalGlEdgeReach(width = 400f, height = 200f, inset = 48f)
        assertEquals(60f to 170f, midBand.position(60f, 170f))
        assertEquals(0f to 200f, midBand.position(30f, 185f))

        // Starting near the right edge keeps zero jump and reaches width moving right.
        val nearRight = TerminalGlEdgeReach(width = 400f, height = 200f, inset = 48f)
        assertEquals(370f to 100f, nearRight.position(370f, 100f))
        assertEquals(400f to 100f, nearRight.position(385f, 100f))

        // Narrow pane (width < 4*inset) caps margin to length/4 and stays monotonic across sweep.
        val narrow = TerminalGlEdgeReach(width = 100f, height = 80f, inset = 48f)
        assertEquals(60f to 40f, narrow.position(60f, 40f))
        var prevX = -1f
        for (x in -10..110 step 5) {
            val mapped = narrow.position(x.toFloat(), 40f).first
            assertTrue("monotonic at $x: $mapped < $prevX", mapped >= prevX)
            prevX = mapped
        }
        assertEquals(0f, narrow.position(25f, 40f).first, 0.01f)
        assertEquals(100f, narrow.position(80f, 40f).first, 0.01f)

        // Starting at/outside bounds, negative inset, and zero dimensions clamp safely.
        val atZero = TerminalGlEdgeReach(width = 400f, height = 200f, inset = 48f)
        assertEquals(0f to 0f, atZero.position(-5f, -5f))
        assertEquals(0f to 0f, atZero.position(-10f, -10f))
        val stylus = TerminalGlEdgeReach(width = 400f, height = 200f, inset = -1f)
        assertEquals(40f to 10f, stylus.position(40f, 10f))
        assertEquals(0f to 200f, stylus.position(-5f, 250f))
        val empty = TerminalGlEdgeReach(width = 0f, height = 0f, inset = 48f)
        assertEquals(0f to 0f, empty.position(10f, 10f))
    }

    @Test
    fun magnifierUsesSixteenDpRoundedCornersInsteadOfCircle() {
        assertEquals(16f, magnifierCornerRadiusPx(1f), 0.01f)
        assertEquals(44f, magnifierCornerRadiusPx(2.75f), 0.01f)
        assertTrue(magnifierCornerRadiusPx(2f) < 50f * 2f)
    }

    @Test
    fun multilineContentDetectionExcludesBareNewlinesAndEmptyText() {
        assertTrue(com.tntmux.terminal.termlib.hasMultilineContent("a\nb"))
        assertTrue(com.tntmux.terminal.termlib.hasMultilineContent("a\r\nb"))
        assertTrue(com.tntmux.terminal.termlib.hasMultilineContent("line\n"))
        assertFalse(com.tntmux.terminal.termlib.hasMultilineContent(""))
        assertFalse(com.tntmux.terminal.termlib.hasMultilineContent("single line"))
        assertFalse(com.tntmux.terminal.termlib.hasMultilineContent("\n"))
        assertFalse(com.tntmux.terminal.termlib.hasMultilineContent("\r\n"))
    }

    @Test
    fun emptySnapshotDoesNotCrashSelectionOrHistoryUpdate() {
        val empty = TerminalSnapshot.empty(0, 0)
        val history = TerminalGlHistory(empty)
        val selection = TerminalGlSelection(history)
        selection.start(0, 0, word = false, time = 1L)
        selection.extend(0, 0, time = 2L)
        selection.drag(0, 0, time = 3L)
        selection.selectAll()
        selection.selectAllVisible()
        selection.moveSelectionUp()
        selection.moveSelectionDown()
        selection.moveSelectionLeft()
        selection.moveSelectionRight()
        assertNull(selection.endInView())
        assertFalse(selection.active)

        // Updating history after scrollback shrinks clamps position instead of throwing.
        val withScrollback =
            TerminalSnapshot.empty(2, 4)
                .copy(
                    scrollback =
                        listOf(
                            org.connectbot.terminal.TerminalLine.empty(0, 4),
                            org.connectbot.terminal.TerminalLine.empty(1, 4),
                        ),
                )
        history.update(withScrollback)
        history.controller.scrollBy(2)
        assertEquals(2, history.controller.scrollbackPosition)
        history.update(TerminalSnapshot.empty(0, 0))
        assertEquals(0, history.controller.scrollbackPosition)
    }
}
