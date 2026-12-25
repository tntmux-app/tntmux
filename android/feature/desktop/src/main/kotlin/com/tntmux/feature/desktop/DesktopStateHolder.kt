package com.tntmux.feature.desktop

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.TileRect
import kotlin.math.hypot

/**
 * The desktop's edits that show before their saves land, how far each clipped grid has panned, when
 * the soft keyboard shows, and what its grips, tmux's prefix, and the menu target hold between
 * touches and keys. DesktopView owns one, so they last as long as the view does.
 * - A camera that a gesture or the cursor follow commits shows ([committed]) until its save lands,
 *   unless a newer camera replaced it first.
 * - A tile's drag shows its bounds as it goes. A finished drag shows where it ended until its save
 *   lands, unless a newer edit of the tile replaced it first. A resize also shows the tile as it
 *   would show, with its grid and text size ([resizes]).
 * - A detach or an exit drops the committed camera and the finished drags, whose saves then land
 *   unseen ([dropEdits], [show]).
 * - Each clipped grid keeps its local [pans]. Nothing saves a pan.
 * - The soft keyboard shows only on request ([keyboardRequested]), for the focused tile while that
 *   tile could take keys ([serveKeyboard]). The user's own hide ends the request, and the desktop
 *   hides a keyboard that nobody asked for ([KeyboardFrame.hidesUnasked], [hideUnaskedAgain]).
 * - A double tap on a grip matches another tmux client's size, one lookup at a time for each tile,
 *   and its result shows as the grip's notice for a while ([gripTapped], [startMatch], [notices]).
 * - Ctrl+B arms tmux's prefix on the tile that takes keys. It lasts until the next key, and only
 *   while that tile takes keys ([prefixKey], [serveKeyboard]).
 * - A tap on the empty desktop shows the [menuTarget] on that desktop area, and the target goes
 *   once that area changes ([menuTargetLeft]).
 *
 * [menuTargetRadius] is the menu target's radius, in pixels.
 */
internal class DesktopStateHolder(menuTargetRadius: Float) {
    /** The committed camera that shows until its save lands, if any. */
    var committed: DesktopViewport? = null
        private set

    /**
     * A transient non-persisted desktop camera shift while a tile-move drag auto-pans against a
     * screen edge. Promoted atomically to [committed] on drop or rolled back on cancel.
     */
    var dragCamera: DesktopViewport? = null
        private set

    /**
     * A transient non-persisted desktop camera shift while the soft keyboard covers the cursor.
     * Kept separate from [committed] so it never exits fullscreen or triggers DataStore writes.
     */
    var keyboardCamera: DesktopViewport? = null
        private set

    private var keyboardCameraBase: DesktopViewport? = null

    /**
     * Whether a manual camera gesture suppressed automatic keyboard shifts until hide or refocus.
     */
    var keyboardCameraSuppressed = false
        private set

    private var cameraEdit = 0L
    private var shownExiting: Boolean? = null
    private val drags = HashMap<String, TileRect>()
    private val previews = HashMap<String, TileRect>()
    private val resizing = HashMap<String, SavedTile>()
    private val tileEdits = HashMap<String, Long>()
    private var nextTileEdit = 0L
    private val gridPans = HashMap<String, GridPan>()
    private val dismissedOverlays = HashMap<String, Long>()
    private val keyboardRequest = SoftKeyboardRequest()
    private var keyboardSeen: Triple<String?, Boolean, Boolean>? = null
    private var dismissal = 0L
    private var imeRestore = 0L
    private var pendingImeRestore: Long? = null
    // refocused and imeAppeared record, until the next frame serves them, that the window took the
    // focus back or that a keyboard came up.
    private var refocused = false
    private var imeAppeared = false
    // Whether the window has the focus, while the desktop watches it.
    private var windowFocused = false
    private var unaskedRechecks = 0
    private var lastGripTap: Pair<String, Long>? = null
    private var lastZoomTap: DesktopZoomTap? = null
    private val matching = HashSet<String>()
    private val gripNotices = HashMap<String, String>()
    private var menuTargetOn: PixelRect? = null
    // The tile on which tmux's prefix was pressed, until the next key press.
    private var prefixTile: String? = null

    /** Cycles through the other tmux clients' sizes for a grip's match. */
    val clientSizes = ClientSizeCycle()

    /** The menu target, which a tap on the empty desktop shows and a tap on it opens. */
    val menuTarget = DesktopMenuTarget(menuTargetRadius)

    /** Each grip's latest notice, by tile ID. */
    val notices: Map<String, String>
        get() = gripNotices

    /** Each tile that a resize shows, as it would show with its new grid and text size. */
    val resizes: Map<String, SavedTile>
        get() = resizing

    /** How far each clipped grid has panned, by tile ID. */
    val pans: Map<String, GridPan>
        get() = gridPans

    /** The tiles being dragged. */
    val dragged: Set<String>
        get() = drags.keys

    /** The tiles whose finished drags await their saves. */
    val previewed: Set<String>
        get() = previews.keys

    /** Whether the user asked for the soft keyboard. */
    var keyboardRequested: Boolean
        get() = keyboardRequest.requested
        set(value) {
            keyboardRequest.set(value)
            dismissingKeyboard = false
            if (!value) clearImeRestore()
        }

    /** Whether the window has lost focus via an explicit focus-loss event. */
    var windowFocusInterrupted = false
        private set

    /**
     * Whether focus just returned after an interruption and fullscreen holds its keyboard fit while
     * the IME restores asynchronously.
     */
    var restoringInterruptedIme = false
        private set

    /** Whether a user-initiated dismissal grace is currently pending for the soft keyboard. */
    var dismissingKeyboard = false
        private set

    /** The tile whose keys the keyboard serves, as the last frame found it ([serveKeyboard]). */
    var keyboardTarget: String? = null
        private set

    /** Whether the keyboard shows for the last frame: asked for, with a tile to serve. */
    var showsKeyboard = false
        private set

    /** Whether the keyboard is up, as the window's insets last reported it ([ime]). */
    var imeShown = false
        private set

    /**
     * Whether a bottom-edge pull could open the keyboard now: a tile could take keys, the keyboard
     * isn't asked for, and it isn't up.
     */
    val keyboardPullable: Boolean
        get() = keyboardTarget != null && !keyboardRequest.requested && !imeShown

    /**
     * Commits [camera], which shows until [cameraSaved] with the edit's number that this returns.
     */
    fun commitCamera(camera: DesktopViewport): Long {
        dragCamera = null
        keyboardCamera = null
        keyboardCameraBase = null
        committed = camera
        return ++cameraEdit
    }

    /** Sets the transient camera shown while an active tile-move drag auto-pans. */
    fun setDragCamera(camera: DesktopViewport) {
        dragCamera = camera
    }

    /** Sets a transient keyboard-avoidance camera computed from [base] without persisting it. */
    fun setKeyboardCamera(base: DesktopViewport, camera: DesktopViewport) {
        keyboardCameraBase = base
        keyboardCamera = camera
    }

    /** Drops any transient keyboard-avoidance camera and clears manual-pan suppression. */
    fun clearKeyboardCamera(): Boolean {
        val changed = keyboardCamera != null
        keyboardCamera = null
        keyboardCameraBase = null
        keyboardCameraSuppressed = false
        return changed
    }

    /**
     * Suppresses automatic keyboard shifts after a manual camera gesture so the user's pan stands
     * until the keyboard hides or focus switches.
     */
    fun suppressKeyboardCamera() {
        keyboardCamera = null
        keyboardCameraBase = null
        keyboardCameraSuppressed = true
    }

    /** Allows automatic keyboard shifts again after focus moves to another tile. */
    fun allowKeyboardCamera() {
        keyboardCameraSuppressed = false
    }

    /** Drops a stale keyboard camera when the underlying [base] viewport changed externally. */
    fun syncKeyboardCamera(base: DesktopViewport) {
        if (keyboardCamera != null && keyboardCameraBase != base) {
            keyboardCamera = null
            keyboardCameraBase = null
        }
    }

    /**
     * Ends camera [edit] as its save lands, and returns whether that changed what shows: its camera
     * stops showing, unless a newer edit replaced it or the edits were dropped.
     */
    fun cameraSaved(edit: Long): Boolean {
        if (edit != cameraEdit) return false
        committed = null
        return true
    }

    /** Drops the committed camera and the finished tile edits, whose saves then land unseen. */
    fun dropEdits() {
        cameraEdit++
        committed = null
        dragCamera = null
        clearKeyboardCamera()
        clearZoomTap()
        tileEdits.clear()
        previews.clear()
        resizing.clear()
    }

    /**
     * Notes whether the desktop is [exiting]. An exit's start or end drops the edits ([dropEdits]).
     * Returns whether it did.
     */
    fun show(exiting: Boolean): Boolean {
        if (shownExiting == exiting) return false
        val dropped = shownExiting != null
        if (dropped) dropEdits()
        shownExiting = exiting
        return dropped
    }

    /** Returns [saved] with each tile where its drag, or else its finished drag, shows it. */
    fun edited(saved: SavedCollection): SavedCollection =
        if (drags.isEmpty() && previews.isEmpty()) saved
        else
            saved.copy(
                tiles =
                    saved.tiles.map { tile ->
                        bounds(tile.id)?.let { tile.copy(bounds = it) } ?: tile
                    },
            )

    /** Where [tileId]'s drag, or else its finished drag, shows it, if either does. */
    fun bounds(tileId: String): TileRect? = drags[tileId] ?: previews[tileId]

    /** Starts a tile edit, and returns its number. */
    fun startTileEdit(): Long = ++nextTileEdit

    /** Shows [tileId]'s drag at [bounds], and a resize's tile as it would show ([resized]). */
    fun dragTile(tileId: String, bounds: TileRect, resized: SavedTile?) {
        drags[tileId] = bounds
        if (resized != null) resizing[tileId] = resized
    }

    /**
     * Ends [tileId]'s drag unsaved, so that the tile shows as saved again, without its resize when
     * the drag was one ([resize]), and rolls back any transient drag auto-pan camera.
     */
    fun cancelTileDrag(tileId: String, resize: Boolean) {
        drags.remove(tileId)
        if (resize) resizing.remove(tileId)
        if (drags.isEmpty()) dragCamera = null
    }

    /**
     * Finishes [tileId]'s drag as tile [edit], which shows where it ended until [tileSaved].
     * Returns those bounds, or null when the tile has no drag.
     */
    fun finishTileDrag(tileId: String, edit: Long): TileRect? {
        val changed = drags.remove(tileId) ?: return null
        tileEdits[tileId] = edit
        previews[tileId] = changed
        return changed
    }

    /**
     * Ends tile [edit] of [tileId] as its save lands, and returns whether that changed what shows:
     * the tile shows as saved, unless a newer edit replaced this one or the edits were dropped.
     */
    fun tileSaved(tileId: String, edit: Long): Boolean {
        if (tileEdits[tileId] != edit) return false
        tileEdits.remove(tileId)
        previews.remove(tileId)
        resizing.remove(tileId)
        return true
    }

    /** How far [tileId]'s grid has panned. */
    fun pan(tileId: String): GridPan = gridPans[tileId] ?: GridPan.NONE

    /** Sets how far [tileId]'s grid has panned. [GridPan.NONE] forgets it. */
    fun setPan(tileId: String, pan: GridPan) {
        if (pan == GridPan.NONE) gridPans.remove(tileId) else gridPans[tileId] = pan
    }

    /** Forgets the pans of the tiles not among [tileIds]. */
    fun keepPans(tileIds: Set<String>) {
        gridPans.keys.retainAll(tileIds)
    }

    /** Hides [tileId]'s disconnected overlay for the stale disconnect [epochMillis]. */
    fun dismissOverlay(tileId: String, epochMillis: Long) {
        dismissedOverlays[tileId] = epochMillis
    }

    /** Restores [tileId]'s disconnected overlay. */
    fun showOverlay(tileId: String) {
        dismissedOverlays.remove(tileId)
    }

    /**
     * Whether [tileId]'s disconnected overlay is currently hidden for [epochMillis]. Automatically
     * clears stale entries when [tileId] returns live ([epochMillis] is null) or enters a new
     * disconnect epoch.
     */
    fun isOverlayDismissed(tileId: String, epochMillis: Long?): Boolean {
        if (epochMillis == null) {
            dismissedOverlays.remove(tileId)
            return false
        }
        val saved = dismissedOverlays[tileId] ?: return false
        if (saved != epochMillis) {
            dismissedOverlays.remove(tileId)
            return false
        }
        return true
    }

    /** Forgets dismissed overlays of tiles not among [tileIds]. */
    fun keepOverlayDismissals(tileIds: Set<String>) {
        dismissedOverlays.keys.retainAll(tileIds)
    }

    /**
     * Serves the frame's keyboard [target]: the focused tile, while it could take keys, even while
     * the keyboard covers it. With no tile focused ([focused] false), the request ends, and tmux's
     * prefix stays armed only while its tile is the target.
     *
     * A closing dialog's field, such as the palette's search or a rename, leaves a real keyboard
     * up, and the window hands it to the terminal's editor as it takes the focus back. Android 15
     * and later hand it over asynchronously, after this frame, so a keyboard that comes up while
     * the window has the focus is nobody's ask either. Only the terminal's editor gets a keyboard
     * this way: a panel's field shows only while no terminal takes keys, and a dialog's field has a
     * window of its own.
     *
     * Returns what the desktop does with the keyboard in this frame. A hide of an unasked keyboard
     * also starts the checks that hide it again ([hideUnaskedAgain]).
     */
    fun serveKeyboard(focused: Boolean, target: String?): KeyboardFrame {
        if (!focused) {
            keyboardRequest.set(false)
            clearImeRestore()
        }
        keyboardTarget = target
        // tmux's prefix stays armed only on its tile, while that tile takes keys.
        if (target != prefixTile) prefixTile = null
        showsKeyboard = keyboardRequest.requested && target != null
        val unasked = (refocused || imeAppeared && windowFocused) && !showsKeyboard
        refocused = false
        imeAppeared = false
        if (unasked) unaskedRechecks = UNASKED_KEYBOARD_RECHECKS
        val restore = pendingImeRestore
        pendingImeRestore = null
        return KeyboardFrame(unasked, watchDismissal(), restore)
    }

    /**
     * Starts a dismissal when the requested keyboard hides for the target it was open on. Any
     * change of target, of the keyboard's visibility, or of the request since starts over.
     */
    private fun watchDismissal(): Long? {
        val seen = Triple(keyboardTarget, imeShown, keyboardRequest.requested)
        if (seen == keyboardSeen) return null
        keyboardSeen = seen
        dismissal++
        val started = keyboardRequest.observe(keyboardTarget, imeShown)
        dismissingKeyboard = started
        return dismissal.takeIf { started }
    }

    /**
     * Ends the request once [dismissal]'s hide has lasted [IME_DISMISS_GRACE_MILLIS]: a hide that
     * outlasts the grace was the user's own (Back or the keyboard's hide). Returns whether the
     * request ended, which it doesn't once a newer frame started over or the keyboard was
     * interrupted.
     */
    fun dismissalLasted(dismissal: Long): Boolean {
        if (dismissal != this.dismissal || !keyboardRequest.requested) return false
        dismissingKeyboard = false
        keyboardRequest.dismissed(keyboardTarget)
        return !keyboardRequest.requested
    }

    /**
     * Whether to hide again a keyboard that nobody asked for, a moment after a frame hid it:
     * Android 15 and later may drop a hide sent while they hand a keyboard over. It does while the
     * keyboard is still up, unasked, and the window has the focus, [UNASKED_KEYBOARD_RECHECKS]
     * times at most. A no, or the desktop hiding ([desktopHidden]), ends the checks until a frame
     * hides a keyboard again.
     */
    fun hideUnaskedAgain(): Boolean {
        val again = unaskedRechecks > 0 && imeShown && windowFocused && !showsKeyboard
        unaskedRechecks = if (again) unaskedRechecks - 1 else 0
        return again
    }

    /** Ends the post-focus-return fit freeze if the IME did not reappear within the grace. */
    fun imeRestoreExpired(token: Long): Boolean {
        if (!restoringInterruptedIme || token != imeRestore) return false
        clearImeRestore()
        return true
    }

    private fun clearImeRestore() {
        restoringInterruptedIme = false
        pendingImeRestore = null
    }

    /** The window's insets report the keyboard up ([visible]) or not. */
    fun ime(visible: Boolean) {
        if (visible && !imeShown) imeAppeared = true
        if (visible) clearImeRestore()
        imeShown = visible
    }

    /**
     * The window took the focus or lost it. Losing it to Home, a dialog, or the notification shade
     * interrupts the keyboard, which isn't a dismissal. Taking it back may leave the terminal's
     * editor a keyboard that nobody asked for ([serveKeyboard]).
     */
    fun windowFocus(focused: Boolean) {
        val wasInterrupted = windowFocusInterrupted
        keyboardRequest.windowFocus(focused)
        if (!focused) {
            dismissingKeyboard = false
            clearImeRestore()
        }
        windowFocused = focused
        windowFocusInterrupted = !focused
        if (focused) {
            refocused = true
            // A keyboard that stayed visible across a focus loss still belongs to the desktop once
            // focus returns, so the next frame re-arms dismissal tracking.
            keyboardSeen = null
            if (wasInterrupted && keyboardRequest.requested && !imeShown) {
                restoringInterruptedIme = true
                pendingImeRestore = ++imeRestore
            }
        }
    }

    /** Starts watching the window's focus, which it has or not ([focused]). */
    fun watchFocus(focused: Boolean) {
        windowFocused = focused
    }

    /** Stops watching the window's focus, and forgets a return to it that no frame served. */
    fun unwatchFocus() {
        refocused = false
        windowFocusInterrupted = false
        clearImeRestore()
    }

    /**
     * The desktop hides under a route, and hides the keyboard at once. While the keyboard is up,
     * that hide is the desktop's, not the user's, so the request stands even if the keyboard is
     * slow to come back after the route, past the dismissal's grace. A keyboard already hidden was
     * the user's to hide, and a dismissal under way stands. The checks that hide an unasked
     * keyboard again end ([hideUnaskedAgain]).
     */
    fun desktopHidden() {
        if (imeShown) {
            keyboardRequest.interrupted()
            dismissingKeyboard = false
            keyboardSeen = null
        }
        clearImeRestore()
        unaskedRechecks = 0
    }

    /**
     * Reads a key press on the tile that takes keys ([keyboardTarget]) as tmux's prefix chord.
     * [prefix] says whether it's the prefix, Ctrl+B. The prefix arms on that tile, and the next
     * press is its command, which tmux's default binding for the key names. The prefix again passes
     * through, as tmux's send-prefix sends it. While no tile takes keys, every key passes.
     */
    fun prefixKey(prefix: Boolean): PrefixKey {
        val target = keyboardTarget ?: return PrefixKey.PASS
        if (prefixTile == null) {
            if (!prefix) return PrefixKey.PASS
            prefixTile = target
            return PrefixKey.ARM
        }
        prefixTile = null
        return if (prefix) PrefixKey.PASS else PrefixKey.COMMAND
    }

    /** Disarms tmux's prefix: a bound action, a covering panel, or the desktop hiding. */
    fun disarmPrefix() {
        prefixTile = null
    }

    /**
     * Notes a tap on [tileId]'s grip that came down at [downTime] and ended at [upTime], and
     * returns whether it's a double tap: its down comes within [doubleTap] of the first tap's up,
     * as Compose detects one.
     */
    fun gripTapped(tileId: String, downTime: Long, upTime: Long, doubleTap: LongRange): Boolean {
        val last = lastGripTap
        if (last != null && last.first == tileId && downTime - last.second in doubleTap) {
            lastGripTap = null
            return true
        }
        lastGripTap = tileId to upTime
        return false
    }

    /** Any touch other than a grip's tap ends a double tap under way on a grip. */
    fun endGripTap() {
        lastGripTap = null
    }

    /**
     * Records a completed quick tap at ([x], [y]) ending at [upTime] on a surface eligible for
     * one-finger tap-and-drag zoom. When the tap landed on a tile body while no tile was focused,
     * [unfocusedTileId] identifies that tile so a follow-up press on the same newly focused tile
     * can still zoom without letting title-bar or edge taps hijack other tiles' terminals.
     */
    fun recordZoomTap(x: Float, y: Float, upTime: Long, unfocusedTileId: String? = null) {
        lastZoomTap = DesktopZoomTap(x, y, upTime, unfocusedTileId)
    }

    /**
     * Consumes any pending one-finger zoom tap on a new press at ([x], [y]) at [downTime], and
     * returns it when the press falls within [doubleTap] ms and [doubleTapSlop] pixels of it.
     */
    fun consumeZoomTap(
        x: Float,
        y: Float,
        downTime: Long,
        doubleTap: LongRange,
        doubleTapSlop: Float,
    ): DesktopZoomTap? {
        val last = lastZoomTap ?: return null
        lastZoomTap = null
        return last.takeIf {
            downTime - it.upTime in doubleTap && hypot(x - it.x, y - it.y) <= doubleTapSlop
        }
    }

    /** Clears any pending one-finger zoom tap. */
    fun clearZoomTap() {
        lastZoomTap = null
    }

    /**
     * Starts matching another tmux client's size for [tileId], whose grip shows [finding] as its
     * notice meanwhile. Returns false while a lookup for the tile is under way: another double tap
     * leaves that lookup to finish.
     */
    fun startMatch(tileId: String, finding: String): Boolean {
        if (!matching.add(tileId)) return false
        gripNotices[tileId] = finding
        return true
    }

    /** Ends [tileId]'s lookup: it found a size or it didn't. */
    fun matchEnded(tileId: String) {
        matching.remove(tileId)
    }

    /** Shows [notice] on [tileId]'s grip, in place of the one it showed. */
    fun showNotice(tileId: String, notice: String) {
        gripNotices[tileId] = notice
    }

    /**
     * Ends [tileId]'s [notice], which has shown for long enough, unless another notice replaced it.
     * Returns whether it did.
     */
    fun noticeShown(tileId: String, notice: String): Boolean {
        if (gripNotices[tileId] != notice) return false
        gripNotices.remove(tileId)
        return true
    }

    /** Forgets the grips' taps and notices, which a detach starts afresh. */
    fun forgetGrips() {
        gripNotices.clear()
        lastGripTap = null
        lastZoomTap = null
    }

    /** Notes that the menu target shows on [place]: its desktop area. */
    fun menuTargetShown(place: PixelRect) {
        menuTargetOn = place
    }

    /** Notes that the menu target has gone. */
    fun menuTargetHidden() {
        menuTargetOn = null
    }

    /**
     * Dismisses the menu target when the desktop no longer shows it where it showed: [place] is the
     * desktop area where one may show now, or null where none may. Returns whether it did.
     */
    fun menuTargetLeft(place: PixelRect?): Boolean {
        if (menuTarget.at == null || menuTargetOn == place) return false
        menuTarget.dismiss()
        return true
    }
}

/**
 * A completed tap at ([x], [y]) ending at [upTime], remembered for one-finger desktop zoom.
 * [unfocusedTileId] is set when the tap landed on a tile body while no tile was focused.
 */
internal class DesktopZoomTap(
    val x: Float,
    val y: Float,
    val upTime: Long,
    val unfocusedTileId: String?,
)

/** What a key press is to tmux's prefix chord ([DesktopStateHolder.prefixKey]). */
internal enum class PrefixKey {
    /** It isn't the chord's: it goes on to the terminal. */
    PASS,

    /** It armed the prefix. */
    ARM,

    /** It's the armed prefix's command. */
    COMMAND,
}

/**
 * What a frame does with the soft keyboard: whether it hides one that nobody asked for
 * ([hidesUnasked]), the [dismissal] it starts to end with [DesktopStateHolder.dismissalLasted] once
 * its grace has passed, and the post-focus-return [imeRestore] fit freeze to end with
 * [DesktopStateHolder.imeRestoreExpired].
 */
internal class KeyboardFrame(
    val hidesUnasked: Boolean,
    val dismissal: Long?,
    val imeRestore: Long?,
)
