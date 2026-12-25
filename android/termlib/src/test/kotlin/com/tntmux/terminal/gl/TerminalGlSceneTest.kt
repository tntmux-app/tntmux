package com.tntmux.terminal.gl

import com.tntmux.terminal.termlib.TerminalGlChromeForTesting
import com.tntmux.terminal.termlib.terminalGlChromeDamageForTesting
import com.tntmux.terminal.termlib.terminalGlImageForTesting
import java.util.BitSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the GL surface draws where, and what a frame repaints (docs/rendering.md, "Frame
 * scheduling").
 */
class TerminalGlSceneTest {
    private fun place(
        left: Int = 0,
        top: Int = 0,
        right: Int = 100,
        bottom: Int = 200,
        layer: Float = 0f,
        background: Int = 0,
        originY: Float = top.toFloat(),
    ) =
        TerminalGlPlacement(
            left.toFloat(),
            originY,
            1f,
            10f,
            left,
            top,
            right,
            bottom,
            layer,
            background,
        )

    private fun List<IntArray>.rects() = map {
        it.toList()
    }
        .sortedWith(compareBy({ it[1] }, { it[0] }))

    @Test
    fun anOccluderInAHigherLayerCutsAHoleAndLowerOnesDont() {
        val slot = place(0, 0, 100, 100, layer = 1f)
        fun visible(vararg occluders: TerminalGlOccluder) =
            TerminalGlRegion.visible(slot, occluders.toList()).rects()
        assertEquals("nothing over it", listOf(listOf(0, 0, 100, 100)), visible())
        assertEquals(
            "a lower or equal layer leaves it whole",
            listOf(listOf(0, 0, 100, 100)),
            visible(TerminalGlOccluder(10, 10, 50, 50, 0f), TerminalGlOccluder(10, 10, 50, 50, 1f)),
        )
        assertEquals(
            "a hole in the middle leaves four bands",
            listOf(
                listOf(0, 0, 100, 10),
                listOf(0, 10, 10, 40),
                listOf(50, 10, 50, 40),
                listOf(0, 50, 100, 50),
            ),
            visible(TerminalGlOccluder(10, 10, 50, 50, 1.5f)),
        )
        assertEquals(
            "an occluder across one edge trims it",
            listOf(listOf(0, 30, 100, 70)),
            visible(TerminalGlOccluder(-20, -20, 120, 30, 2f)),
        )
        assertEquals(
            "one over it all leaves nothing",
            emptyList<List<Int>>(),
            visible(TerminalGlOccluder(0, 0, 100, 100, 9f)),
        )
        assertEquals(
            "one beside it changes nothing",
            listOf(listOf(0, 0, 100, 100)),
            visible(TerminalGlOccluder(100, 0, 150, 100, 9f)),
        )
        assertEquals(
            "two holes",
            listOf(
                listOf(0, 0, 100, 10),
                listOf(0, 10, 10, 10),
                listOf(20, 10, 80, 10),
                listOf(0, 20, 50, 80),
                listOf(60, 20, 40, 80),
            ),
            visible(
                TerminalGlOccluder(10, 10, 20, 20, 2f),
                TerminalGlOccluder(50, 20, 60, 100, 2f),
            ),
        )
        assertEquals(
            "an empty slot shows nothing",
            emptyList<List<Int>>(),
            TerminalGlRegion.visible(place(0, 0, 0, 10), emptyList()),
        )
        assertNull(TerminalGlRegion.intersect(intArrayOf(0, 0, 10, 10), intArrayOf(10, 0, 10, 10)))
        assertEquals(
            listOf(5, 5, 5, 5),
            TerminalGlRegion.intersect(intArrayOf(0, 0, 10, 10), intArrayOf(5, 5, 10, 10))!!
                .toList(),
        )
    }

    @Test
    fun aFrameRepaintsWhatChangedSinceTheLast() {
        val planner = TerminalGlScenePlanner()
        val rows = HashMap<Long, BitSet>()
        fun frame(
            slots: Map<Long, TerminalGlPlacement>,
            occluders: List<TerminalGlOccluder> = emptyList(),
        ) = planner.damage(slots, occluders, { rows[it] }, { 20 }, { 2f }).rects()
        val a = place(0, 0, 100, 200)
        val b = place(100, 0, 200, 200, layer = 1f)
        assertEquals(
            "the first frame paints every slot",
            listOf(listOf(0, 0, 100, 200), listOf(100, 0, 100, 200)),
            frame(mapOf(1L to a, 2L to b)),
        )
        assertEquals(
            "nothing changed, nothing repaints",
            emptyList<List<Int>>(),
            frame(mapOf(1L to a, 2L to b)),
        )
        rows[1L] = BitSet().apply { set(3) }
        assertEquals(
            "a changed row repaints as a band with its ink, and a pixel each way for snapping",
            listOf(listOf(0, 27, 100, 16)),
            frame(mapOf(1L to a, 2L to b)),
        )
        rows.clear()
        val moved = a.copy(originY = 20f, top = 20, bottom = 220)
        assertEquals(
            "a moved slot repaints where it was and where it is",
            listOf(listOf(0, 0, 100, 220)),
            frame(mapOf(1L to moved, 2L to b)),
        )
        assertEquals(
            "a new background repaints the slot",
            listOf(listOf(100, 0, 100, 200)),
            frame(mapOf(1L to moved, 2L to b.copy(background = 5))),
        )
        assertEquals(
            "a slot that goes repaints where it was",
            listOf(listOf(100, 0, 100, 200)),
            frame(mapOf(1L to moved)),
        )
        val drawer = TerminalGlOccluder(0, 0, 40, 300, Float.MAX_VALUE)
        assertEquals(
            "an occluder that comes repaints under it",
            listOf(listOf(0, 0, 40, 300)),
            frame(mapOf(1L to moved), listOf(drawer)),
        )
        assertEquals(emptyList<List<Int>>(), frame(mapOf(1L to moved), listOf(drawer)))
        assertEquals(
            "one that moves repaints both places",
            listOf(listOf(0, 0, 60, 300)),
            frame(mapOf(1L to moved), listOf(drawer.copy(right = 60))),
        )
        assertEquals(
            "one that goes repaints where it was",
            listOf(listOf(0, 0, 60, 300)),
            frame(mapOf(1L to moved)),
        )
        val panel = TerminalGlOccluder(0, 0, 100, 150, Float.MAX_VALUE)
        frame(mapOf(1L to moved), listOf(panel))
        rows[1L] =
            BitSet().apply {
                set(3)
                set(15)
            }
        assertEquals(
            "changed rows repaint only where they show: row 3 sits under a panel",
            listOf(listOf(0, 167, 100, 16)),
            frame(mapOf(1L to moved), listOf(panel)),
        )
        rows[1L] = BitSet().apply { set(3) }
        assertEquals(
            "a row wholly under it repaints nothing",
            emptyList<List<Int>>(),
            frame(mapOf(1L to moved), listOf(panel)),
        )
        frame(mapOf(1L to moved), listOf(panel.copy(bottom = 300)))
        rows[1L] = BitSet().apply { set(15) }
        assertEquals(
            "nor does a terminal covered whole",
            emptyList<List<Int>>(),
            frame(mapOf(1L to moved), listOf(panel.copy(bottom = 300))),
        )
        rows.clear()
        frame(mapOf(1L to moved))
        planner.clear()
        assertEquals(
            "a new surface paints everything again",
            listOf(listOf(0, 20, 100, 200)),
            frame(mapOf(1L to moved)),
        )
    }

    @Test
    fun rowBandsTakeEachSlotsOwnScaleAndPad() {
        val planner = TerminalGlScenePlanner()
        val zoomed = TerminalGlPlacement(0f, 100f, 2f, 10f, 0, 100, 300, 500, 0f, 0)
        planner.damage(mapOf(7L to zoomed), emptyList(), { null }, { 20 }, { 1f })
        val changed =
            BitSet().apply {
                set(0)
                set(1)
                set(5)
            }
        val damage =
            planner.damage(
                mapOf(7L to zoomed),
                emptyList(),
                { changed },
                { 20 },
                { if (it == 7L) 3f else 0f },
            )
        assertEquals(
            "rows 0-1 and 5 at scale 2, widened by 3 layout pixels and a pixel each way, clipped to the slot",
            listOf(listOf(0, 100, 300, 47), listOf(0, 193, 300, 34)),
            damage.rects(),
        )
    }

    private val grey = 0xFF191919.toInt()

    @Test
    fun chromeDrawsEachLayersItemsAroundItsTerminalsAndOpaqueFillsHideLowerOnes() {
        val chrome = TerminalGlChromeForTesting()
        val title = terminalGlImageForTesting("title", 30, 10)
        chrome.frame(
            TerminalGlChrome(
                grey,
                listOf(
                    TerminalGlChromeLayer(
                        1f,
                        listOf(
                            TerminalGlFill(50, 50, 150, 150, 0xFF202020.toInt()),
                            TerminalGlPicture(55, 52, title),
                        ),
                        over =
                            listOf(
                                TerminalGlFill(140, 140, 150, 150, 0x80FFFFFF.toInt()),
                                TerminalGlFill(50, 50, 150, 51, 0xFF6750A4.toInt()),
                            ),
                    ),
                    TerminalGlChromeLayer(
                        0f,
                        listOf(
                            TerminalGlFill(0, 0, 100, 100, 0xFF303030.toInt()),
                            TerminalGlFill(0, 0, 10, 10, 0),
                            TerminalGlFill(5, 5, 5, 50, 0xFF303030.toInt()),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(
            "the lower layer first; a clear or empty fill draws nothing",
            listOf(listOf(0, 1, 1), listOf(1, 3, 5)),
            chrome.ranges,
        )
        val (low, high, picture, over) = chrome.instances
        assertEquals(
            "a fill tints the white texel",
            listOf(0f, 0f, 100f, 100f, 0f, 0f, 1f, 1f),
            low.take(8),
        )
        assertEquals(listOf(0x30 / 255f, 0x30 / 255f, 0x30 / 255f, 1f), low.takeLast(4))
        assertEquals(listOf(50f, 50f, 100f, 100f), high.take(4))
        assertEquals(
            "a picture keeps its own colors, texel for pixel, after the white texel",
            listOf(55f, 52f, 30f, 10f, 2f, 0f, 32f, 10f),
            picture.take(8),
        )
        assertEquals(-1f, picture[11])
        assertEquals("a translucent fill is premultiplied", 0x80 / 255f, over[8], 1e-6f)
        assertEquals(0x80 / 255f, over[11], 1e-6f)
        assertEquals(
            "only opaque fills hide lower layers' terminals, and a border within its tile's surface adds nothing",
            listOf(
                TerminalGlOccluder(0, 0, 100, 100, 0f),
                TerminalGlOccluder(50, 50, 150, 150, 1f),
            ),
            chrome.occluders,
        )
        assertEquals(
            "the white texel, then the title",
            listOf(listOf(0, 0, 1, 1), listOf(2, 0, 30, 10)),
            chrome.takeUploads(),
        )
    }

    @Test
    fun chromeImagesUploadOnceAndAFullTextureKeepsOnlyTheFramesOwn() {
        val chrome = TerminalGlChromeForTesting(atlasSize = 64)
        val images = (0 until 10).map { terminalGlImageForTesting("image $it", 20, 20) }
        fun frame(vararg shown: Int) =
            chrome.frame(
                TerminalGlChrome(
                    grey,
                    listOf(
                        TerminalGlChromeLayer(
                            0f,
                            shown.map { TerminalGlPicture(it * 20, 0, images[it]) },
                        ),
                    ),
                ),
            )
        frame(*(0 until 8).toList().toIntArray())
        val generation = chrome.generation
        assertEquals(
            "eight images on three shelves, after the white texel",
            listOf(
                listOf(0, 0, 1, 1),
                listOf(2, 0, 20, 20),
                listOf(23, 0, 20, 20),
                listOf(0, 21, 20, 20),
                listOf(21, 21, 20, 20),
                listOf(42, 21, 20, 20),
                listOf(0, 42, 20, 20),
                listOf(21, 42, 20, 20),
                listOf(42, 42, 20, 20),
            ),
            chrome.takeUploads(),
        )
        frame(7, 0)
        assertEquals("shown again, nothing uploads", emptyList<List<Int>>(), chrome.takeUploads())
        frame(7, 8)
        assertEquals(
            "one that no longer fits clears the texture for this frame's alone",
            generation + 1,
            chrome.generation,
        )
        assertEquals(
            listOf(listOf(0, 0, 1, 1), listOf(2, 0, 20, 20), listOf(23, 0, 20, 20)),
            chrome.takeUploads(),
        )
        assertEquals(listOf(2f, 23f), chrome.instances.map { it[4] })
        chrome.frame(
            TerminalGlChrome(
                grey,
                listOf(
                    TerminalGlChromeLayer(
                        0f,
                        listOf(
                            TerminalGlPicture(
                                0,
                                0,
                                terminalGlImageForTesting("wide", 70, 10),
                            ),
                            TerminalGlPicture(0, 30, images[8]),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(
            "one that can never fit is left out, the rest kept",
            generation + 1,
            chrome.generation,
        )
        assertEquals(listOf(listOf(0f, 30f)), chrome.instances.map { it.take(2) })
        // As wide as the texture but for the white texel's columns, and as tall: neither beside nor
        // below it.
        chrome.frame(
            TerminalGlChrome(
                grey,
                listOf(
                    TerminalGlChromeLayer(
                        0f,
                        listOf(
                            TerminalGlPicture(
                                0,
                                0,
                                terminalGlImageForTesting("big", 62, 63),
                            ),
                        ),
                    ),
                ),
            ),
        )
        assertEquals("nor does one that fits no cleared texture", generation + 1, chrome.generation)
        assertEquals(emptyList<List<Float>>(), chrome.instances)
    }

    @Test
    fun newChromeRepaintsWhatCameWentMovedOrChangedOrder() {
        val a = TerminalGlFill(0, 0, 10, 10, 0xFF101010.toInt())
        val b = TerminalGlFill(20, 0, 30, 10, 0xFF202020.toInt())
        val title = TerminalGlPicture(40, 0, terminalGlImageForTesting("title", 5, 5))
        fun chrome(vararg layers: TerminalGlChromeLayer, background: Int = grey) =
            TerminalGlChrome(background, layers.toList())
        fun damage(before: TerminalGlChrome?, after: TerminalGlChrome) =
            terminalGlChromeDamageForTesting(before, after)
                ?.sortedWith(
                    compareBy({ it[1] }, { it[0] }, { it[2] }),
                )
        val first = chrome(TerminalGlChromeLayer(0f, listOf(a, b, title)))
        assertNull("the first chrome repaints everything", damage(null, first))
        assertNull(
            "so does a new background",
            damage(first, chrome(TerminalGlChromeLayer(0f, listOf(a, b, title)), background = 0)),
        )
        assertEquals(
            "equal chrome repaints nothing",
            emptyList<List<Int>>(),
            damage(
                first,
                chrome(
                    TerminalGlChromeLayer(
                        0f,
                        listOf(
                            a.copy(),
                            b,
                            TerminalGlPicture(40, 0, terminalGlImageForTesting("title", 5, 5)),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(
            "a moved fill, where it was and is",
            listOf(listOf(0, 0, 10, 10), listOf(0, 5, 10, 10)),
            damage(
                first,
                chrome(TerminalGlChromeLayer(0f, listOf(a.copy(top = 5, bottom = 15), b, title))),
            ),
        )
        assertEquals(
            "a recolored fill",
            listOf(listOf(20, 0, 10, 10), listOf(20, 0, 10, 10)),
            damage(
                first,
                chrome(
                    TerminalGlChromeLayer(0f, listOf(a, b.copy(color = 0xFF000000.toInt()), title)),
                ),
            ),
        )
        assertEquals(
            "a new image under the same place",
            listOf(listOf(40, 0, 5, 5), listOf(40, 0, 6, 5)),
            damage(
                first,
                chrome(
                    TerminalGlChromeLayer(
                        0f,
                        listOf(
                            a,
                            b,
                            TerminalGlPicture(40, 0, terminalGlImageForTesting("other", 6, 5)),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(
            "a change of order repaints the layer",
            listOf(
                listOf(0, 0, 10, 10),
                listOf(0, 0, 10, 10),
                listOf(20, 0, 10, 10),
                listOf(20, 0, 10, 10),
                listOf(40, 0, 5, 5),
                listOf(40, 0, 5, 5),
            ),
            damage(first, chrome(TerminalGlChromeLayer(0f, listOf(b, a, title)))),
        )
        assertEquals(
            "so does moving an item over the terminals",
            6,
            damage(first, chrome(TerminalGlChromeLayer(0f, listOf(a, b), over = listOf(title))))!!
                .size,
        )
        assertEquals(
            "a layer that came or went",
            listOf(listOf(0, 0, 10, 10), listOf(20, 0, 10, 10), listOf(40, 0, 5, 5)),
            damage(first, chrome(TerminalGlChromeLayer(1f, listOf(a, b, title))))
                .orEmpty()
                .distinct(),
        )
    }

    @Test
    fun aFrameDrawsEachLayersChromeAroundItsTerminalsInOrder() {
        val chrome = TerminalGlChromeForTesting()
        chrome.frame(
            TerminalGlChrome(
                grey,
                listOf(
                    TerminalGlChromeLayer(
                        1f,
                        listOf(TerminalGlFill(50, 50, 150, 150, 0xFF202020.toInt())),
                    ),
                    TerminalGlChromeLayer(
                        0f,
                        listOf(TerminalGlFill(0, 0, 100, 100, 0xFF303030.toInt())),
                        over = listOf(TerminalGlFill(90, 90, 100, 100, 0xFF808080.toInt())),
                    ),
                ),
            ),
        )
        val low = place(10, 10, 90, 90, layer = 0f, background = 0x000000)
        val high = place(60, 60, 140, 140, layer = 1f, background = 0x112233)
        assertEquals(
            listOf(
                "clear 0,0,200,200 ff191919",
                "chrome 0-1 0,0,200,200",
                // The lower terminal shows only where the higher tile's opaque chrome doesn't cover
                // it.
                "clear 10,10,80,40 ff000000",
                "terminal 0 10,10,80,40",
                "clear 10,50,40,40 ff000000",
                "terminal 0 10,50,40,40",
                "chrome 1-2 0,0,200,200",
                "chrome 2-3 0,0,200,200",
                "clear 60,60,80,80 ff112233",
                "terminal 1 60,60,80,80",
            ),
            chrome.steps(listOf(intArrayOf(0, 0, 200, 200)), grey, listOf(low, high)),
        )
        assertEquals(
            "a damaged band draws only what crosses it",
            listOf(
                "clear 0,95,200,10 ff191919",
                "chrome 0-1 0,95,200,10",
                "chrome 1-2 0,95,200,10",
                "chrome 2-3 0,95,200,10",
                "clear 60,95,80,10 ff112233",
                "terminal 1 60,95,80,10",
            ),
            chrome.steps(listOf(intArrayOf(0, 95, 200, 10)), grey, listOf(low, high)),
        )
        // A rect starts at what covers it: nothing under a terminal's or a tile's opaque surface is
        // drawn.
        assertEquals(
            "a changed row inside a terminal draws only the terminal",
            listOf(
                "clear 70,100,50,10 ff112233",
                "terminal 1 70,100,50,10",
            ),
            chrome.steps(listOf(intArrayOf(70, 100, 50, 10)), grey, listOf(low, high)),
        )
        assertEquals(
            "on a tile's surface, from its chrome",
            listOf("chrome 2-3 55,52,10,5"),
            chrome.steps(listOf(intArrayOf(55, 52, 10, 5)), grey, listOf(low, high)),
        )
        assertEquals(
            "chrome away from the rect isn't drawn",
            listOf("clear 10,10,30,20 ff000000", "terminal 0 10,10,30,20"),
            chrome.steps(listOf(intArrayOf(10, 10, 30, 20)), grey, listOf(low, high)),
        )
    }

    @Test
    fun aPreviewDrawsThePlanWhereItsCameraPutsIt() {
        // Half size, moved by (20, 10): a desktop pixel v lands at 20 + v/2 across and 10 + v/2
        // down, as the shader rounds; terminals, occluders, covers, and chrome bounds alike.
        val chrome = TerminalGlChromeForTesting()
        chrome.frame(
            TerminalGlChrome(
                grey,
                listOf(
                    TerminalGlChromeLayer(
                        1f,
                        listOf(TerminalGlFill(50, 50, 150, 150, 0xFF202020.toInt())),
                    ),
                    TerminalGlChromeLayer(
                        0f,
                        listOf(TerminalGlFill(0, 0, 100, 100, 0xFF303030.toInt())),
                        over = listOf(TerminalGlFill(90, 90, 100, 100, 0xFF808080.toInt())),
                    ),
                ),
            ),
        )
        val low = place(10, 10, 90, 90, layer = 0f, background = 0x000000)
        val high = place(60, 60, 140, 140, layer = 1f, background = 0x112233)
        val preview = TerminalGlPreview(0.5f, 20f, 10f)
        assertEquals(
            listOf(
                "clear 0,0,200,200 ff191919",
                "chrome 0-1 0,0,200,200",
                "clear 25,15,40,20 ff000000",
                "terminal 0 25,15,40,20",
                "clear 25,35,20,20 ff000000",
                "terminal 0 25,35,20,20",
                "chrome 1-2 0,0,200,200",
                "chrome 2-3 0,0,200,200",
                "clear 50,40,40,40 ff112233",
                "terminal 1 50,40,40,40",
            ),
            chrome.steps(listOf(intArrayOf(0, 0, 200, 200)), grey, listOf(low, high), preview),
        )
        assertEquals(
            "a rect on the higher tile's surface, as previewed, starts at its chrome",
            listOf("chrome 2-3 46,36,2,2"),
            chrome.steps(listOf(intArrayOf(46, 36, 2, 2)), grey, listOf(low, high), preview),
        )
        assertEquals(
            "placed, it lies in the lower terminal",
            listOf("clear 46,36,2,2 ff000000", "terminal 0 46,36,2,2"),
            chrome.steps(listOf(intArrayOf(46, 36, 2, 2)), grey, listOf(low, high)),
        )
        assertEquals(
            "chrome whose previewed bounds miss the rect isn't drawn",
            listOf("clear 96,40,3,3 ff191919"),
            chrome.steps(listOf(intArrayOf(96, 40, 3, 3)), grey, listOf(low, high), preview),
        )
        assertEquals(
            "no preview draws as placed",
            chrome.steps(listOf(intArrayOf(0, 0, 200, 200)), grey, listOf(low, high)),
            chrome.steps(
                listOf(intArrayOf(0, 0, 200, 200)),
                grey,
                listOf(low, high),
                TerminalGlPreview.NONE,
            ),
        )
        // A new preview moves everything, so its frame repaints the whole surface; the same one
        // again nothing more.
        val planner = TerminalGlScenePlanner()
        assertFalse("none at first", planner.previewChanged(TerminalGlPreview.NONE))
        assertTrue(planner.previewChanged(preview))
        assertFalse(planner.previewChanged(preview))
        assertTrue(planner.previewChanged(TerminalGlPreview(0.5f, 21f, 10f)))
        assertTrue("and back", planner.previewChanged(TerminalGlPreview.NONE))
        planner.previewChanged(preview)
        planner.clear()
        assertFalse(
            "a new surface repaints everything anyway, from no preview",
            planner.previewChanged(TerminalGlPreview.NONE),
        )
    }
}
