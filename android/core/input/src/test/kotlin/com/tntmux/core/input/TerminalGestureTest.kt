package com.tntmux.core.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalGestureTest {
    private fun touch(id: Long, x: Float, y: Float, pane: ULong? = 7u) =
        TerminalTouch(id, x, y, pane)

    private fun gesture(otherPane: ULong? = 7u) =
        TerminalGesture(touch(1, 0f, 0f), touch(2, 100f, 0f, otherPane), 10f)

    private fun translated(x: Float, y: Float) = listOf(touch(1, x, y), touch(2, 100f + x, y))

    @Test
    fun parallelVerticalMovementScrollsTheOriginPaneInEitherDirection() {
        for (sign in listOf(-1f, 1f)) {
            val g = gesture()
            assertEquals(7uL, g.scrollPane)
            assertEquals(TerminalGestureAction.SCROLL, g.observe(translated(0f, 11f * sign)))
            assertEquals(11f * sign, g.scrollPixels, 0f)
            assertEquals(
                TerminalGestureAction.SCROLL,
                g.observe(translated(0f, 15f * sign).reversed()),
            )
            assertEquals(4f * sign, g.scrollPixels, 0f)
            assertEquals(1f, g.scale, 0f)
        }
    }

    @Test
    fun slopAndHorizontalMovementDoNotChooseAnAction() {
        val g = gesture()
        for ((x, y) in listOf(0f to 0f, 0f to 10f, 20f to 0f, 20f to 24f)) {
            assertEquals(TerminalGestureAction.PENDING, g.observe(translated(x, y)))
            assertEquals(0f, g.scrollPixels, 0f)
        }
        assertEquals(TerminalGestureAction.SCROLL, g.observe(translated(20f, 25f)))
        assertEquals(25f, g.scrollPixels, 0f)
    }

    @Test
    fun pinchRequiresSlopAndDominanceOverTranslation() {
        val g = gesture()
        assertEquals(
            TerminalGestureAction.PENDING,
            g.observe(listOf(touch(1, -10f, 0f), touch(2, 110f, 0f))),
        )
        assertEquals(
            TerminalGestureAction.PENDING,
            g.observe(listOf(touch(1, -5f, 12f), touch(2, 125f, 12f))),
        )
        assertEquals(
            TerminalGestureAction.PINCH,
            g.observe(listOf(touch(1, -20f, 0f), touch(2, 120f, 0f))),
        )
        assertEquals(1.4f, g.scale, .00001f)
        assertEquals(0f, g.scrollPixels, 0f)
    }

    @Test
    fun equalMixedMotionStaysPendingUntilOneMeaningfullyDominates() {
        val g = gesture()
        assertEquals(
            TerminalGestureAction.PENDING,
            g.observe(listOf(touch(1, -20f, 20f), touch(2, 120f, 20f))),
        )
        assertEquals(
            TerminalGestureAction.SCROLL,
            g.observe(listOf(touch(1, -20f, 30f), touch(2, 120f, 30f))),
        )
    }

    @Test
    fun crossPaneAndUnownedOriginsCannotScrollButCanPinch() {
        for (pane in listOf<ULong?>(8u, null)) {
            val g = gesture(pane)
            assertNull(g.scrollPane)
            assertEquals(TerminalGestureAction.PENDING, g.observe(translated(0f, 30f)))
            assertEquals(
                TerminalGestureAction.PINCH,
                g.observe(listOf(touch(1, -30f, 0f), touch(2, 130f, 0f))),
            )
        }
        val empty = TerminalGesture(touch(1, 0f, 0f, null), touch(2, 100f, 0f, null), 10f)
        assertNull(empty.scrollPane)
        assertEquals(TerminalGestureAction.PENDING, empty.observe(translated(0f, 30f)))
    }

    @Test
    fun selectedActionsAreLatchedAndFingerCrossingDoesNotChangeOrigin() {
        val scroll = gesture()
        scroll.observe(translated(0f, 20f))
        assertEquals(
            TerminalGestureAction.SCROLL,
            scroll.observe(listOf(touch(1, 160f, 30f, 8u), touch(2, -60f, 30f, 8u))),
        )
        assertEquals(7uL, scroll.scrollPane)
        assertEquals(10f, scroll.scrollPixels, 0f)
        val pinch = gesture()
        pinch.observe(listOf(touch(1, -20f, 0f), touch(2, 120f, 0f)))
        assertEquals(TerminalGestureAction.PINCH, pinch.observe(translated(0f, 100f)))
        assertEquals(0f, pinch.scrollPixels, 0f)
    }

    @Test
    fun fingerLossAdditionReplacementAndCancellationDrainUntilAllUp() {
        for (points in
            listOf(
                emptyList(),
                listOf(touch(1, 0f, 20f)),
                translated(0f, 20f) + touch(3, 50f, 20f),
                listOf(touch(3, 0f, 20f), touch(2, 100f, 20f)),
                listOf(touch(1, 0f, 20f), touch(3, 100f, 20f)),
            )) {
            val g = gesture()
            assertEquals(TerminalGestureAction.DRAINING, g.observe(points))
            assertEquals(TerminalGestureAction.DRAINING, g.observe(translated(0f, 40f)))
            assertEquals(0f, g.scrollPixels, 0f)
        }
        val g = gesture()
        g.observe(translated(0f, 20f))
        assertEquals(TerminalGestureAction.DRAINING, g.drain())
        assertEquals(0f, g.scrollPixels, 0f)
    }

    @Test
    fun fullscreenTwoFingerSwipeIsHorizontalOnlyAndCommitsWhenAFingerLifts() {
        fun swipe() = TerminalGesture(touch(1, 0f, 0f), touch(2, 100f, 0f), 10f, true)
        // Outside fullscreen, horizontal motion still chooses nothing.
        val plain = gesture()
        assertEquals(TerminalGestureAction.PENDING, plain.observe(translated(-80f, 0f)))
        assertEquals(TerminalGestureAction.DRAINING, plain.observe(listOf(touch(2, 20f, 0f))))
        assertFalse(plain.swipeSettles)
        // A claimed swipe records where the strip starts; the handler follows each event's delta
        // after.
        val left = swipe()
        assertEquals(TerminalGestureAction.PENDING, left.observe(translated(-10f, 0f)))
        assertEquals(TerminalGestureAction.SWIPE, left.observe(translated(-40f, 5f)))
        assertEquals(-40f, left.swipeX, 0f)
        assertEquals(TerminalGestureAction.SWIPE, left.observe(translated(-70f, 0f)))
        assertEquals(-40f, left.swipeX, 0f)
        assertFalse(left.swipeSettles)
        // Lifting a finger settles the strip, however short or diagonal; the strip decides where.
        assertEquals(TerminalGestureAction.DRAINING, left.observe(listOf(touch(2, 30f, 0f))))
        assertTrue(left.swipeSettles)
        assertEquals(0f, left.scrollPixels, 0f)
        val right = swipe()
        right.observe(translated(70f, 0f))
        right.observe(emptyList())
        assertEquals(70f, right.swipeX, 0f)
        assertTrue(right.swipeSettles)
        // A third finger or a replacement cancels instead.
        val third = swipe()
        third.observe(translated(-80f, 0f))
        assertEquals(
            TerminalGestureAction.DRAINING,
            third.observe(translated(-80f, 0f) + touch(3, 50f, 0f)),
        )
        third.observe(emptyList())
        assertFalse(third.swipeSettles)
        val replaced = swipe()
        replaced.observe(translated(-80f, 0f))
        replaced.observe(listOf(touch(1, -80f, 0f), touch(3, 20f, 0f)))
        assertFalse(replaced.swipeSettles)
        // Diagonal or spreading motion is neither a swipe nor (without dominance) a pinch.
        assertEquals(TerminalGestureAction.PENDING, swipe().observe(translated(-20f, 20f)))
        assertEquals(
            TerminalGestureAction.PENDING,
            swipe().observe(listOf(touch(1, -80f, 0f), touch(2, 100f, 0f))),
        )
        // Vertical history scrolling and pinch keep their meaning in fullscreen.
        assertEquals(TerminalGestureAction.SCROLL, swipe().observe(translated(0f, 40f)))
        assertEquals(
            TerminalGestureAction.PINCH,
            swipe().observe(listOf(touch(1, -30f, 0f), touch(2, 130f, 0f))),
        )
    }

    @Test
    fun coincidentStartNeverProducesInfiniteScale() {
        val g = TerminalGesture(touch(1, 0f, 0f), touch(2, 0f, 0f), 10f)
        assertEquals(
            TerminalGestureAction.PENDING,
            g.observe(listOf(touch(1, 0f, 0f), touch(2, 0f, 0f))),
        )
        assertTrue(g.scale.isFinite())
    }

    @Test
    fun rowsRetainFractionsAndUseTheCurrentOutputAnchor() {
        val rows = TerminalScrollRows()
        assertEquals(0, rows.consume(3f, 10f, 2, 20))
        assertEquals(1, rows.consume(8f, 10f, 5, 23))
        assertEquals(0, rows.consume(-4f, 10f, 6, 23))
        assertEquals(-1, rows.consume(-8f, 10f, 6, 23))
        assertEquals(0, rows.consume(1f, 10f, 5, 23))
    }

    @Test
    fun boundariesDiscardOutwardRemaindersAndLargeOverscroll() {
        val rows = TerminalScrollRows()
        assertEquals(0, rows.consume(8f, 10f, 3, 3))
        assertEquals(-1, rows.consume(-10f, 10f, 3, 3))
        assertEquals(1, rows.consume(100f, 10f, 2, 3))
        assertEquals(-1, rows.consume(-10f, 10f, 3, 3))
        assertEquals(-2, rows.consume(-100f, 10f, 2, 3))
        assertEquals(0, rows.consume(-8f, 10f, 0, 3))
        assertEquals(1, rows.consume(10f, 10f, 0, 3))
        assertEquals(0, rows.consume(20f, 10f, 0, 0))
    }
}
