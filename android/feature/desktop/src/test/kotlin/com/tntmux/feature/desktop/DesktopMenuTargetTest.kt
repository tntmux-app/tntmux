package com.tntmux.feature.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The empty desktop's way to the menu, decided apart from DesktopView. */
class DesktopMenuTargetTest {
    private val target = DesktopMenuTarget(36f)

    @Test
    fun aTapOnTheEmptyDesktopWithNothingFocusedShowsItAndATapOnItOpensTheMenu() {
        assertFalse(target.down(100f, 200f, blank = true))
        assertEquals(MenuTargetTap.SHOW, target.tapped())
        assertEquals(100f to 200f, target.at)
        // Anywhere within its reach, over a tile's edge too (DesktopView says that down isn't
        // blank).
        assertFalse("on it: nothing dismissed", target.down(125f, 225f, blank = false))
        assertEquals(MenuTargetTap.OPEN, target.tapped())
        assertNull("opening takes it away", target.at)
        // The next tap shows one again.
        target.down(10f, 10f, blank = true)
        assertEquals(MenuTargetTap.SHOW, target.tapped())
        assertEquals(10f to 10f, target.at)
    }

    @Test
    fun aTapWithATileFocusedShowsNothingSoATapThenADragFromThereStillPans() {
        // A tap with a tile focused clears focus (the desktop's own): its down isn't blank, and no
        // target shows.
        target.down(100f, 200f, blank = false)
        assertEquals(MenuTargetTap.NONE, target.tapped())
        assertNull(target.at)
        // A drag from the same point: no target to dismiss, no menu.
        assertFalse(target.down(100f, 200f, blank = true))
        assertFalse(target.other())
        assertNull(target.at)
    }

    @Test
    fun aDownElsewhereDismissesItAndItsOwnTapMayShowAnother() {
        target.down(100f, 200f, blank = true)
        target.tapped()
        assertTrue("just past its reach", target.down(100f, 236.5f, blank = true))
        assertNull(target.at)
        assertEquals("a blank tap there shows it there", MenuTargetTap.SHOW, target.tapped())
        assertEquals(100f to 236.5f, target.at)
        // On a tile: dismissed, and that tap is the tile's.
        assertTrue(target.down(300f, 50f, blank = false))
        assertEquals(MenuTargetTap.NONE, target.tapped())
        assertNull(target.at)
    }

    @Test
    fun aTouchOnItThatBecomesAnythingButATapDismissesIt() {
        target.down(100f, 200f, blank = true)
        target.tapped()
        // A pan, a pinch, another finger, a hold, the edge's claim, a cancel: the desktop calls
        // them other.
        assertFalse(target.down(100f, 200f, blank = false))
        assertTrue(target.other())
        assertNull(target.at)
        assertEquals(
            "and its lift, if the desktop asked, is nothing",
            MenuTargetTap.NONE,
            target.tapped(),
        )
        // Without a target, other dismisses nothing.
        assertFalse(target.other())
    }

    @Test
    fun anythingBeforeItsTapForgetsWhatTheTouchWas() {
        // A blank down that becomes something else never shows a target at its lift.
        target.down(100f, 200f, blank = true)
        target.other()
        assertEquals(MenuTargetTap.NONE, target.tapped())
        assertNull(target.at)
    }

    @Test
    fun itsTimeOrTheDesktopChangingTakesItAway() {
        assertFalse("nothing shows", target.dismiss())
        target.down(100f, 200f, blank = true)
        target.tapped()
        assertTrue(target.dismiss())
        assertNull(target.at)
        assertFalse(target.dismiss())
        // Taken away under a finger already on it: that finger's tap opens nothing.
        target.down(100f, 200f, blank = true)
        target.tapped()
        assertFalse(target.down(110f, 210f, blank = false))
        assertTrue(target.dismiss())
        assertEquals(MenuTargetTap.NONE, target.tapped())
    }
}
