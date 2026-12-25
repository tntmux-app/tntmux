package com.tntmux.feature.desktop

import com.tntmux.core.model.SavedFrameRates
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.testing.TerminalFixture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TileFrameRatesTest {
    @Test
    fun defaultSavedFrameRatesUseTheDefaultRenderingPolicy() {
        assertEquals("the default rule", TileFrameRates(), SavedFrameRates().policy())
    }

    private val rates = TileFrameRates()

    /** On a 1000×2000 desktop with 10 px columns. */
    private fun classify(
        rect: PixelRect,
        focused: Boolean = false,
        policy: TileFrameRates = rates,
        cell: Float = 10f,
    ) = policy.classify(rect, cell, 1000, 2000, focused)

    @Test
    fun watchedAndFocusedTilesKeepTheFullRateAndOthersAreSlowed() {
        assertEquals(TileRateClass.FULL, classify(PixelRect(0, 0, 400, 300)))
        // The left edge may be up to three columns off screen.
        assertEquals(TileRateClass.FULL, classify(PixelRect(-30, 0, 400, 300)))
        assertEquals(TileRateClass.REDUCED, classify(PixelRect(-31, 0, 400, 300)))
        // At least a fifth of the tile in view: one mostly below the screen.
        assertEquals(TileRateClass.FULL, classify(PixelRect(0, 1940, 400, 300)))
        assertEquals(TileRateClass.REDUCED, classify(PixelRect(0, 1941, 400, 300)))
        // A tile mostly off the right edge still has its left edge in view.
        assertEquals(TileRateClass.FULL, classify(PixelRect(900, 0, 400, 300)))
        // Focus wins wherever the tile shows; nothing shown is hidden.
        assertEquals(TileRateClass.FULL, classify(PixelRect(-300, 1990, 400, 300), focused = true))
        assertEquals(TileRateClass.HIDDEN, classify(PixelRect(1000, 0, 400, 300)))
        assertEquals(TileRateClass.HIDDEN, classify(PixelRect(-400, 0, 400, 300), focused = true))
        assertEquals(TileRateClass.HIDDEN, classify(PixelRect(0, 2000, 400, 300)))
        // Zoomed out, columns narrow, and the slop narrows with them.
        assertEquals(TileRateClass.FULL, classify(PixelRect(-15, 0, 400, 300), cell = 5f))
        assertEquals(TileRateClass.REDUCED, classify(PixelRect(-16, 0, 400, 300), cell = 5f))
        // The parameters are tweakable; off, every shown tile keeps the full rate.
        assertEquals(
            TileRateClass.FULL,
            classify(PixelRect(-60, 0, 400, 300), policy = rates.copy(leftSlopColumns = 6)),
        )
        assertEquals(
            TileRateClass.REDUCED,
            classify(PixelRect(0, 1701, 400, 300), policy = rates.copy(minVisibleArea = 1f)),
        )
        assertEquals(
            TileRateClass.FULL,
            classify(PixelRect(-300, 0, 400, 300), policy = rates.copy(enabled = false)),
        )
        for (invalid in
            listOf(
                { TileFrameRates(reducedFps = 0) },
                { TileFrameRates(minVisibleArea = 1.5f) },
                { TileFrameRates(minVisibleArea = -0.1f) },
                { TileFrameRates(leftSlopColumns = -1) },
            )) {
            assertThrows(IllegalArgumentException::class.java) { invalid() }
        }
    }

    @Test
    fun theDumpSwitchOverridesTheSavedPolicyAndRepliesWithTheRuleThatApplies() {
        var saved: SavedPreferences? = SavedPreferences()
        val rates = TileRates()
        fun command(vararg args: String) = rates.command(args.toList()) { saved }
        assertNull(command("--tile-layers", "on"))
        assertNull(command())
        assertEquals(TileFrameRates(), rates.policy(SavedFrameRates()))
        assertEquals("tile rates off\n", command("--tile-rates", "off"))
        assertFalse(rates.enabled)
        assertEquals(
            "off whatever Settings say",
            TileFrameRates(enabled = false),
            rates.policy(SavedFrameRates(enabled = true)),
        )
        assertEquals("tile rates: pass on or off\n", command("--tile-rates"))
        assertFalse("a malformed command changes nothing", rates.enabled)
        assertEquals(
            "tile rates on: left edge 3 columns, 20% shown, 10 fps\n",
            command("--tile-rates", "on"),
        )
        assertTrue(rates.enabled)
        assertEquals(
            "Settings can turn it off",
            TileFrameRates(enabled = false),
            rates.policy(SavedFrameRates(enabled = false)),
        )
        // The reply names the values that apply, as Settings tune them.
        saved = SavedPreferences(tileFrameRates = SavedFrameRates(true, 99, 35, 5))
        assertEquals(
            "tile rates on: left edge 20 columns, 35% shown, 5 fps\n",
            command("--tile-rates", "on"),
        )
        saved = SavedPreferences(tileFrameRates = SavedFrameRates(enabled = false))
        assertEquals("tile rates off in Settings\n", command("--tile-rates", "on"))
        assertTrue("the switch itself is on", rates.enabled)
        saved = null
        assertEquals("tile rates on, Settings not loaded\n", command("--tile-rates", "on"))
        // A saved value out of range (an older build's, or a hand edit) is coerced, never rejected.
        assertEquals(TileFrameRates(true, 20, 1f, 30), SavedFrameRates(true, 99, 150, 120).policy())
        assertEquals(TileFrameRates(false, 0, 0f, 1), SavedFrameRates(false, -5, -10, 0).policy())
        assertEquals(TileFrameRates(true, 6, 0.35f, 5), SavedFrameRates(true, 6, 35, 5).policy())
        assertEquals(
            SavedFrameRates(true, 20, 100, 30),
            SavedFrameRates(true, 99, 150, 120).coerced(),
        )
        assertEquals(SavedFrameRates(false, 0, 0, 1), SavedFrameRates(false, -5, -10, 0).coerced())
    }

    @Test
    fun theClassifierWritesARateOnlyWhenTheClassChangesAndClassesGesturesEvery200Ms() {
        val f = TerminalFixture()
        val controller = f.create()
        f.runCurrent()
        // Tiles without an owner yet are classed and skipped, slowed ones too.
        fun tiles(left: Int) =
            listOf(
                RatedTile(controller, PixelRect(left, 0, 400, 300), 10f, focused = false),
                RatedTile(null, PixelRect(0, 0, 400, 300), 10f, focused = false),
                RatedTile(null, PixelRect(-100, 0, 400, 300), 10f, focused = false),
            )
        val classifier = FrameRateClassifier()
        classifier.apply(tiles(-100), 1000, 2000, rates)
        assertEquals(listOf<Int?>(10), f.engine.outputLimits)
        classifier.apply(tiles(-200), 1000, 2000, rates)
        assertEquals("an unchanged class writes nothing", listOf<Int?>(10), f.engine.outputLimits)
        classifier.apply(tiles(-2000), 1000, 2000, rates)
        assertEquals(
            "a hidden tile keeps its rate until shown",
            listOf<Int?>(10),
            f.engine.outputLimits,
        )
        var classed = 0
        assertTrue(
            classifier.throttled(
                1_000,
                {
                    classed++
                    tiles(0)
                },
                1000,
                2000,
                rates,
            ),
        )
        assertEquals(listOf(10, null), f.engine.outputLimits)
        assertFalse(
            "skipped, for the caller to class at rest",
            classifier.throttled(
                1_199,
                {
                    classed++
                    tiles(-100)
                },
                1000,
                2000,
                rates,
            ),
        )
        assertEquals("within 200 ms of the last, a gesture doesn't class", 1, classed)
        assertTrue(
            classifier.throttled(
                1_200,
                {
                    classed++
                    tiles(-100)
                },
                1000,
                2000,
                rates.copy(reducedFps = 5),
            ),
        )
        assertEquals(listOf(10, null, 5), f.engine.outputLimits)
        f.close(controller)
    }
}
