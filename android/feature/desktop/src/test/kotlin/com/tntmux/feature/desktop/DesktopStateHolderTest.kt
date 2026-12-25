package com.tntmux.feature.desktop

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.host
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The desktop's edits that show before their saves land, raced against them, its grids' pans, when
 * its soft keyboard shows, and its grips', tmux's prefix's, and the menu target's state.
 */
class DesktopStateHolderTest {
    private val holder = DesktopStateHolder(menuTargetRadius = 30f)
    private val camera = DesktopViewport(10f, 20f, 0.5f)

    private fun tile(id: String, bounds: TileRect) =
        SavedTile(
            id,
            host().id,
            host().connectionFingerprint(),
            42u,
            SessionTargetIdentity(1u, 2u, 3u),
            windowId = 1u,
            grid = TerminalGrid(80, 24),
            bounds = bounds,
        )

    private val saved =
        SavedCollection(
            tiles =
                listOf(
                    tile("a", TileRect(0f, 0f, 400f, 300f)),
                    tile("b", TileRect(500f, 0f, 400f, 300f)),
                ),
            viewport = camera,
        )
    private val moved = TileRect(100f, 0f, 400f, 300f)
    private val resized = TileRect(100f, 0f, 600f, 300f)

    @Test
    fun aCommittedCameraShowsUntilItsSaveLandsUnlessANewerOneReplacedIt() {
        assertNull(holder.committed)
        val first = holder.commitCamera(camera)
        assertEquals(camera, holder.committed)
        val newer = camera.copy(x = 30f)
        val second = holder.commitCamera(newer)
        assertFalse("the older save lands unseen", holder.cameraSaved(first))
        assertEquals(newer, holder.committed)
        assertTrue(holder.cameraSaved(second))
        assertNull(holder.committed)
        // A dropped camera's save lands unseen too.
        val dropped = holder.commitCamera(camera)
        holder.dropEdits()
        assertNull(holder.committed)
        assertFalse(holder.cameraSaved(dropped))
    }

    @Test
    fun aTileShowsItsDragThenWhereItEndedUntilItsSaveLands() {
        assertSame("nothing edited", saved, holder.edited(saved))
        val edit = holder.startTileEdit()
        holder.dragTile("a", moved, null)
        assertEquals(setOf("a"), holder.dragged)
        holder.edited(saved).let {
            assertEquals(moved, it.tiles[0].bounds)
            assertSame(saved.tiles[1], it.tiles[1])
        }
        // The finished drag shows where it ended.
        assertEquals(moved, holder.finishTileDrag("a", edit))
        assertEquals(emptySet<String>(), holder.dragged)
        assertEquals(setOf("a"), holder.previewed)
        assertEquals(moved, holder.edited(saved).tiles[0].bounds)
        // A newer edit's drag shows over it, and a resize shows the tile as it would show. The
        // older edit's save then lands unseen.
        val newer = holder.startTileEdit()
        val shown = saved.tiles[0].copy(bounds = resized, grid = TerminalGrid(160, 24))
        holder.dragTile("a", resized, shown)
        assertEquals(resized, holder.bounds("a"))
        assertEquals(mapOf("a" to shown), holder.resizes)
        assertEquals(resized, holder.finishTileDrag("a", newer))
        assertFalse(holder.tileSaved("a", edit))
        assertEquals(resized, holder.bounds("a"))
        assertEquals(mapOf("a" to shown), holder.resizes)
        // Its own save shows the tile as saved.
        assertTrue(holder.tileSaved("a", newer))
        assertNull(holder.bounds("a"))
        assertEquals(emptyMap<String, SavedTile>(), holder.resizes)
        assertSame(saved, holder.edited(saved))
        // A tile without a drag has none to finish.
        assertNull(holder.finishTileDrag("b", holder.startTileEdit()))
    }

    @Test
    fun aCancelledDragShowsTheTileAsItShowedBefore() {
        holder.dragTile("a", resized, saved.tiles[0].copy(bounds = resized))
        holder.cancelTileDrag("a", resize = true)
        assertNull(holder.bounds("a"))
        assertEquals(emptyMap<String, SavedTile>(), holder.resizes)
        // A move cancelled while an earlier move awaits its save shows that one.
        val edit = holder.startTileEdit()
        holder.dragTile("a", moved, null)
        holder.finishTileDrag("a", edit)
        holder.dragTile("a", resized, null)
        holder.dragTile("b", moved, null)
        holder.setDragCamera(camera)
        assertEquals(camera, holder.dragCamera)
        // Cancelling one tile drag keeps dragCamera while another drag remains active.
        holder.cancelTileDrag("b", resize = false)
        assertEquals(camera, holder.dragCamera)
        holder.cancelTileDrag("a", resize = false)
        assertEquals(moved, holder.bounds("a"))
        assertNull(holder.dragCamera)
        // Committing or dropping edits also clears dragCamera.
        holder.dragTile("a", moved, null)
        holder.setDragCamera(camera)
        val cameraEdit = holder.commitCamera(camera)
        assertNull(holder.dragCamera)
        assertEquals(camera, holder.committed)
        assertTrue(holder.cameraSaved(cameraEdit))
        holder.setDragCamera(camera)
        holder.dropEdits()
        assertNull(holder.dragCamera)
    }

    @Test
    fun anExitDropsTheEdits() {
        assertFalse("normal frame", holder.show(exiting = false))
        holder.commitCamera(camera)
        val edit = holder.startTileEdit()
        holder.dragTile("a", resized, saved.tiles[0].copy(bounds = resized))
        holder.finishTileDrag("a", edit)
        assertFalse(holder.show(exiting = false))
        assertEquals(camera, holder.committed)
        assertEquals(resized, holder.bounds("a"))
        // An exit drops them, and the tile's save then lands unseen.
        holder.dragTile("b", moved, null)
        assertTrue(holder.show(exiting = true))
        assertNull(holder.committed)
        assertEquals(emptyMap<String, SavedTile>(), holder.resizes)
        assertNull(holder.bounds("a"))
        assertFalse(holder.tileSaved("a", edit))
        // A drag in progress stays until the view ends its gesture.
        assertEquals(setOf("b"), holder.dragged)
    }

    @Test
    fun eachGridKeepsItsPanWhileItsTileLasts() {
        assertEquals(GridPan.NONE, holder.pan("a"))
        holder.setPan("a", GridPan(2, 3))
        holder.setPan("b", GridPan(0, 1))
        assertEquals(GridPan(2, 3), holder.pan("a"))
        // No pan is none at all.
        holder.setPan("a", GridPan.NONE)
        assertEquals(mapOf("b" to GridPan(0, 1)), holder.pans)
        // A closed tile's pan goes.
        holder.setPan("a", GridPan(1, 0))
        holder.keepPans(setOf("a"))
        assertEquals(mapOf("a" to GridPan(1, 0)), holder.pans)
    }

    @Test
    fun theKeyboardShowsOnRequestForTheFocusedTileWhileItTakesKeys() {
        assertFalse(holder.serveKeyboard(true, "a").hidesUnasked)
        assertFalse(holder.showsKeyboard)
        assertTrue("a pull can open it", holder.keyboardPullable)
        holder.keyboardRequested = true
        holder.serveKeyboard(true, "a")
        assertEquals("a", holder.keyboardTarget)
        assertTrue(holder.showsKeyboard)
        assertFalse(holder.keyboardPullable)
        // A tile that can't take keys, under a pane edit or a panel, keeps the request for later.
        holder.serveKeyboard(true, null)
        assertFalse(holder.showsKeyboard)
        assertTrue(holder.keyboardRequested)
        assertFalse(holder.keyboardPullable)
        // Clearing the focus ends it.
        holder.serveKeyboard(false, null)
        assertFalse(holder.keyboardRequested)
        // A keyboard that is up can't be pulled open.
        holder.ime(true)
        holder.serveKeyboard(true, "a")
        assertFalse(holder.keyboardPullable)
    }

    @Test
    fun aHideOnTheKeyboardsOwnTargetThatOutlastsTheGraceIsTheUsersDismissal() {
        holder.keyboardRequested = true
        holder.ime(true)
        assertNull("shown for a", holder.serveKeyboard(true, "a").dismissal)
        holder.ime(false)
        val hidden = holder.serveKeyboard(true, "a").dismissal!!
        assertNull("a frame alike doesn't start over", holder.serveKeyboard(true, "a").dismissal)
        assertTrue(holder.dismissalLasted(hidden))
        assertFalse(holder.keyboardRequested)
        // A handoff to b hides the keyboard for a moment: b never had it, and a's hide ends
        // nothing.
        holder.keyboardRequested = true
        holder.ime(true)
        holder.serveKeyboard(true, "a")
        holder.ime(false)
        val handedOver = holder.serveKeyboard(true, "a").dismissal!!
        assertNull(holder.serveKeyboard(true, "b").dismissal)
        assertFalse(holder.dismissalLasted(handedOver))
        assertTrue(holder.keyboardRequested)
        // A request that ended meanwhile, at the drawer's toggle, ends nothing more.
        holder.ime(true)
        holder.serveKeyboard(true, "b")
        holder.ime(false)
        val toggled = holder.serveKeyboard(true, "b").dismissal!!
        holder.keyboardRequested = false
        assertFalse(holder.dismissalLasted(toggled))
        // A keyboard back up within the grace ends nothing either.
        holder.keyboardRequested = true
        holder.ime(true)
        holder.serveKeyboard(true, "b")
        holder.ime(false)
        val back = holder.serveKeyboard(true, "b").dismissal!!
        holder.ime(true)
        assertNull(holder.serveKeyboard(true, "b").dismissal)
        assertFalse(holder.dismissalLasted(back))
        assertTrue(holder.keyboardRequested)
    }

    @Test
    fun aRouteOrTheWindowLosingTheFocusInterruptsTheKeyboardWithoutDismissingIt() {
        holder.keyboardRequested = true
        holder.ime(true)
        holder.serveKeyboard(true, "a")
        // The desktop hides the keyboard under a route: however long it then stays hidden, that's
        // no dismissal.
        holder.desktopHidden()
        holder.ime(false)
        assertNull(holder.serveKeyboard(true, "a").dismissal)
        // Nor is the keyboard going with the window's focus, to Home, a dialog, or the shade.
        holder.ime(true)
        holder.serveKeyboard(true, "a")
        holder.windowFocus(false)
        holder.ime(false)
        assertNull(holder.serveKeyboard(true, "a").dismissal)
        assertTrue(holder.keyboardRequested)
        // A keyboard already hidden was the user's to hide: a route then leaves the dismissal be.
        holder.ime(true)
        holder.serveKeyboard(true, "a")
        holder.ime(false)
        val dismissed = holder.serveKeyboard(true, "a").dismissal!!
        holder.desktopHidden()
        assertTrue(holder.dismissalLasted(dismissed))
        assertFalse(holder.keyboardRequested)
        // The window losing the focus within the grace interrupts a dismissal under way.
        holder.keyboardRequested = true
        holder.ime(true)
        holder.serveKeyboard(true, "a")
        holder.ime(false)
        val interrupted = holder.serveKeyboard(true, "a").dismissal!!
        holder.windowFocus(false)
        assertTrue(holder.windowFocusInterrupted)
        assertFalse(holder.dismissingKeyboard)
        assertFalse(holder.dismissalLasted(interrupted))
        assertTrue(holder.keyboardRequested)
        // If the IME hid during focus loss and stays hidden on return, clearing keyboardSeen must
        // not trigger a false dismissal, and fullscreen holds its keyboard fit until the IME
        // restores or the grace expires.
        holder.ime(false)
        assertNull(holder.serveKeyboard(true, "a").dismissal)
        holder.windowFocus(true)
        assertFalse(holder.windowFocusInterrupted)
        assertTrue(holder.restoringInterruptedIme)
        val restore = holder.serveKeyboard(true, "a")
        assertNull(restore.dismissal)
        assertNotNull(restore.imeRestore)
        assertFalse(holder.imeRestoreExpired(restore.imeRestore!! - 1))
        assertTrue(holder.imeRestoreExpired(restore.imeRestore!!))
        assertFalse(holder.restoringInterruptedIme)
        assertFalse(holder.imeRestoreExpired(restore.imeRestore!!))
        assertTrue(holder.keyboardRequested)
        holder.windowFocus(false)
        assertTrue(holder.windowFocusInterrupted)
        holder.unwatchFocus()
        assertFalse(holder.windowFocusInterrupted)
        // A keyboard that stayed visible across a focus loss still dismisses once focus returns.
        holder.ime(true)
        holder.serveKeyboard(true, "a")
        holder.windowFocus(false)
        holder.windowFocus(true)
        assertNull(holder.serveKeyboard(true, "a").dismissal)
        holder.ime(false)
        val afterFocusReturn = holder.serveKeyboard(true, "a").dismissal
        assertNotNull(afterFocusReturn)
        assertTrue(holder.dismissingKeyboard)
        assertTrue(holder.dismissalLasted(afterFocusReturn!!))
        assertFalse(holder.dismissingKeyboard)
        assertFalse(holder.keyboardRequested)
        // Returning from a route with the keyboard still visible re-arms dismissal tracking too.
        holder.keyboardRequested = true
        holder.ime(true)
        holder.serveKeyboard(true, "a")
        holder.desktopHidden()
        assertNull(holder.serveKeyboard(true, "a").dismissal)
        holder.ime(false)
        val afterRouteReturn = holder.serveKeyboard(true, "a").dismissal
        assertNotNull(afterRouteReturn)
        assertTrue(holder.dismissalLasted(afterRouteReturn!!))
        assertFalse(holder.keyboardRequested)
    }

    @Test
    fun theDesktopHidesAKeyboardThatNobodyAskedFor() {
        // A dialog's field brings a keyboard up while the dialog has the window's focus: it's the
        // dialog's.
        holder.watchFocus(false)
        holder.ime(true)
        assertFalse(holder.serveKeyboard(true, "a").hidesUnasked)
        // The dialog closes, and the window hands its keyboard to the terminal's editor: it goes,
        // once.
        holder.windowFocus(true)
        assertTrue(holder.serveKeyboard(true, "a").hidesUnasked)
        assertFalse(holder.serveKeyboard(true, "a").hidesUnasked)
        holder.ime(true)
        assertFalse("still the same keyboard", holder.serveKeyboard(true, "a").hidesUnasked)
        // Android 15 and later hand it over after that frame: one that comes up while the window
        // has the focus goes too.
        holder.ime(false)
        assertFalse(holder.serveKeyboard(true, "a").hidesUnasked)
        holder.ime(true)
        assertTrue(holder.serveKeyboard(true, "a").hidesUnasked)
        // A keyboard asked for stays.
        holder.keyboardRequested = true
        holder.windowFocus(true)
        holder.ime(false)
        holder.ime(true)
        assertFalse(holder.serveKeyboard(true, "a").hidesUnasked)
        // A return to the window's focus that no frame served is forgotten once the desktop stops
        // watching it.
        holder.keyboardRequested = false
        holder.windowFocus(true)
        holder.unwatchFocus()
        assertFalse(holder.serveKeyboard(true, "a").hidesUnasked)
    }

    @Test
    fun anUnaskedKeyboardThatStaysUpGoesAgainAFewTimesAtMost() {
        holder.watchFocus(true)
        assertFalse("nothing hidden yet", holder.hideUnaskedAgain())
        holder.ime(true)
        assertTrue(holder.serveKeyboard(true, "a").hidesUnasked)
        repeat(UNASKED_KEYBOARD_RECHECKS) { assertTrue(holder.hideUnaskedAgain()) }
        assertFalse(holder.hideUnaskedAgain())
        // The keyboard going, the window losing the focus, a route hiding the desktop, or the
        // keyboard asked for stops the checks, for good.
        for ((name, stop) in
            listOf<Pair<String, () -> Unit>>(
                "gone" to { holder.ime(false) },
                "focus" to { holder.windowFocus(false) },
                "route" to { holder.desktopHidden() },
                "request" to
                    {
                        holder.keyboardRequested = true
                        holder.serveKeyboard(true, "a")
                    },
            )) {
            holder.keyboardRequested = false
            holder.ime(false)
            holder.windowFocus(true)
            holder.ime(true)
            assertTrue(name, holder.serveKeyboard(true, "a").hidesUnasked)
            assertTrue(name, holder.hideUnaskedAgain())
            stop()
            assertFalse(name, holder.hideUnaskedAgain())
            holder.ime(true)
            holder.windowFocus(true)
            assertFalse(name, holder.hideUnaskedAgain())
        }
    }

    @Test
    fun aSecondTapOnTheSameGripSoonAfterTheFirstIsADoubleTap() {
        val doubleTap = 40L..300L
        assertFalse(holder.gripTapped("a", downTime = 0, upTime = 50, doubleTap))
        assertTrue(holder.gripTapped("a", downTime = 200, upTime = 250, doubleTap))
        assertFalse("a third starts over", holder.gripTapped("a", 300, 350, doubleTap))
        assertFalse("a bounce", holder.gripTapped("a", 360, 380, doubleTap))
        assertFalse("too late", holder.gripTapped("a", 1_000, 1_050, doubleTap))
        assertFalse("another grip's", holder.gripTapped("b", 1_100, 1_150, doubleTap))
        // Another touch in between, or a detach, ends a double tap under way.
        holder.endGripTap()
        assertFalse(holder.gripTapped("b", 1_200, 1_250, doubleTap))
        holder.forgetGrips()
        assertFalse(holder.gripTapped("b", 1_300, 1_350, doubleTap))
    }

    @Test
    fun aGripMatchesOneLookupAtATimeAndItsNoticeLastsUntilItsTimeOrANewerOne() {
        assertTrue(holder.startMatch("a", "Finding"))
        assertEquals(mapOf("a" to "Finding"), holder.notices)
        assertFalse("one lookup at a time", holder.startMatch("a", "Finding"))
        assertTrue("each tile its own", holder.startMatch("b", "Finding"))
        holder.matchEnded("a")
        holder.showNotice("a", "Matched")
        assertEquals("Matched", holder.notices["a"])
        assertTrue("once the lookup ended", holder.startMatch("a", "Finding"))
        holder.matchEnded("a")
        holder.showNotice("a", "Matched again")
        assertFalse("a newer notice stays", holder.noticeShown("a", "Matched"))
        assertTrue(holder.noticeShown("a", "Matched again"))
        assertNull(holder.notices["a"])
        // A detach forgets the notices.
        holder.forgetGrips()
        assertTrue(holder.notices.isEmpty())
    }

    @Test
    fun tmuxsPrefixArmsOnTheTileThatTakesKeysUntilTheNextKey() {
        assertEquals("nothing takes keys", PrefixKey.PASS, holder.prefixKey(prefix = true))
        holder.serveKeyboard(true, "a")
        assertEquals(PrefixKey.PASS, holder.prefixKey(prefix = false))
        assertEquals(PrefixKey.ARM, holder.prefixKey(prefix = true))
        assertEquals(PrefixKey.COMMAND, holder.prefixKey(prefix = false))
        assertEquals("the command ended it", PrefixKey.PASS, holder.prefixKey(prefix = false))
        // The prefix twice sends it through.
        holder.prefixKey(prefix = true)
        assertEquals(PrefixKey.PASS, holder.prefixKey(prefix = true))
        assertEquals(PrefixKey.PASS, holder.prefixKey(prefix = false))
        // It stays armed on its tile while that tile takes keys, and only then.
        holder.prefixKey(prefix = true)
        holder.serveKeyboard(true, "a")
        assertEquals(PrefixKey.COMMAND, holder.prefixKey(prefix = false))
        holder.prefixKey(prefix = true)
        holder.serveKeyboard(true, "b")
        assertEquals("focus moved", PrefixKey.PASS, holder.prefixKey(prefix = false))
        holder.prefixKey(prefix = true)
        holder.serveKeyboard(true, null)
        holder.serveKeyboard(true, "b")
        assertEquals("nothing took keys", PrefixKey.PASS, holder.prefixKey(prefix = false))
        // A bound action, a covering panel, or the desktop hiding disarms it.
        holder.serveKeyboard(true, "b")
        holder.prefixKey(prefix = true)
        holder.disarmPrefix()
        assertEquals(PrefixKey.PASS, holder.prefixKey(prefix = false))
    }

    @Test
    fun theMenuTargetGoesOnceItsDesktopAreaChanges() {
        val place = PixelRect(0, 0, 400, 300)
        assertFalse("none shows", holder.menuTargetLeft(null))
        holder.menuTarget.down(100f, 100f, blank = true)
        assertEquals(MenuTargetTap.SHOW, holder.menuTarget.tapped())
        holder.menuTargetShown(place)
        assertFalse(holder.menuTargetLeft(place))
        assertEquals(100f to 100f, holder.menuTarget.at)
        assertTrue("a smaller area", holder.menuTargetLeft(PixelRect(0, 0, 400, 200)))
        assertNull(holder.menuTarget.at)
        holder.menuTargetHidden()
        // Focus, an exit, a popup, or the desktop hiding leaves no place for one.
        holder.menuTarget.down(100f, 100f, blank = true)
        holder.menuTarget.tapped()
        holder.menuTargetShown(place)
        assertTrue(holder.menuTargetLeft(null))
        assertNull(holder.menuTarget.at)
        // A target already gone, at its time, has nothing to dismiss, wherever it showed.
        holder.menuTarget.down(100f, 100f, blank = true)
        holder.menuTarget.tapped()
        holder.menuTargetShown(place)
        holder.menuTarget.dismiss()
        assertFalse(holder.menuTargetLeft(null))
    }

    @Test
    fun keyboardCameraLifecycleTracksBaseSyncSuppressionAndClear() {
        val base = DesktopViewport(10f, 20f, 1.5f)
        val shifted = DesktopViewport(10f, 80f, 1.5f)
        assertNull(holder.keyboardCamera)
        assertFalse(holder.clearKeyboardCamera())

        holder.setKeyboardCamera(base, shifted)
        assertEquals(shifted, holder.keyboardCamera)
        // Same base keeps it; a different base drops it.
        holder.syncKeyboardCamera(base)
        assertEquals(shifted, holder.keyboardCamera)
        holder.syncKeyboardCamera(DesktopViewport(0f, 0f, 1f))
        assertNull(holder.keyboardCamera)

        // Suppressing clears the shift and blocks automatic shifts until allowed or cleared.
        holder.setKeyboardCamera(base, shifted)
        holder.suppressKeyboardCamera()
        assertNull(holder.keyboardCamera)
        assertTrue(holder.keyboardCameraSuppressed)
        holder.allowKeyboardCamera()
        assertFalse(holder.keyboardCameraSuppressed)

        // Commit clears the transient camera without leaving stale state.
        holder.setKeyboardCamera(base, shifted)
        holder.commitCamera(DesktopViewport(5f, 5f, 1f))
        assertNull(holder.keyboardCamera)

        holder.setKeyboardCamera(base, shifted)
        assertTrue(holder.clearKeyboardCamera())
        assertNull(holder.keyboardCamera)

        holder.setKeyboardCamera(base, shifted)
        holder.suppressKeyboardCamera()
        holder.dropEdits()
        assertNull(holder.keyboardCamera)
        assertFalse(holder.keyboardCameraSuppressed)
    }

    @Test
    fun overlayDismissalsTrackDisconnectEpochsAndClearOnLiveNewEpochOrRemoval() {
        val holder = DesktopStateHolder(10f)
        assertFalse(holder.isOverlayDismissed("a", 1_000L))
        holder.dismissOverlay("a", 1_000L)
        holder.dismissOverlay("b", 2_000L)
        assertTrue(holder.isOverlayDismissed("a", 1_000L))
        assertTrue(holder.isOverlayDismissed("b", 2_000L))

        // A new disconnect epoch clears the previous dismissal automatically.
        assertFalse(holder.isOverlayDismissed("a", 3_000L))
        assertFalse(holder.isOverlayDismissed("a", 1_000L))

        // Returning live (null epoch) clears the dismissal automatically.
        holder.dismissOverlay("a", 3_000L)
        assertFalse(holder.isOverlayDismissed("a", null))
        assertFalse(holder.isOverlayDismissed("a", 3_000L))

        // Explicit showOverlay and tile removal clear dismissals.
        holder.dismissOverlay("a", 4_000L)
        holder.showOverlay("a")
        assertFalse(holder.isOverlayDismissed("a", 4_000L))

        holder.keepOverlayDismissals(setOf("a"))
        assertFalse(holder.isOverlayDismissed("b", 2_000L))
    }

    @Test
    fun zoomTapMemoryEnforcesTimingDistanceSingleUseAndLifecycleClears() {
        val holder = DesktopStateHolder(10f)
        val doubleTap = 40L..300L
        assertNull(holder.consumeZoomTap(100f, 100f, 150L, doubleTap, 48f))

        // Within timing window and spatial slop matches once, preserves unfocusedTileId, and
        // consumes the tap.
        holder.recordZoomTap(100f, 100f, upTime = 1_000L, unfocusedTileId = "a")
        val matched = holder.consumeZoomTap(130f, 130f, downTime = 1_120L, doubleTap, 48f)
        assertNotNull(matched)
        assertEquals("a", matched!!.unfocusedTileId)
        assertNull(
            "consumed on first check",
            holder.consumeZoomTap(100f, 100f, 1_160L, doubleTap, 48f),
        )

        // Bounce (< 40 ms), timeout (> 300 ms), and outside slop all reject and consume.
        holder.recordZoomTap(100f, 100f, upTime = 2_000L)
        assertNull("bounce", holder.consumeZoomTap(100f, 100f, 2_020L, doubleTap, 48f))
        assertNull(
            "stale tap cleared after bounce",
            holder.consumeZoomTap(100f, 100f, 2_100L, doubleTap, 48f),
        )

        holder.recordZoomTap(100f, 100f, upTime = 3_000L)
        assertNull("too late", holder.consumeZoomTap(100f, 100f, 3_400L, doubleTap, 48f))

        holder.recordZoomTap(100f, 100f, upTime = 4_000L)
        assertNull("too far", holder.consumeZoomTap(150f, 100f, 4_100L, doubleTap, 48f))

        // Explicit clear, dropEdits, and forgetGrips all clear any pending tap.
        holder.recordZoomTap(100f, 100f, upTime = 5_000L)
        holder.clearZoomTap()
        assertNull(holder.consumeZoomTap(100f, 100f, 5_100L, doubleTap, 48f))

        holder.recordZoomTap(100f, 100f, upTime = 6_000L)
        holder.dropEdits()
        assertNull(holder.consumeZoomTap(100f, 100f, 6_100L, doubleTap, 48f))

        holder.recordZoomTap(100f, 100f, upTime = 7_000L)
        holder.forgetGrips()
        assertNull(holder.consumeZoomTap(100f, 100f, 7_100L, doubleTap, 48f))
    }
}
