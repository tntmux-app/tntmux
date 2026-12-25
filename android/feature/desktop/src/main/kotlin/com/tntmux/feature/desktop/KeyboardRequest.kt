package com.tntmux.feature.desktop

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * How long the keyboard may stay hidden during a focus handoff before it is the user's dismissal.
 */
internal const val IME_DISMISS_GRACE_MILLIS = 500L

/**
 * After the desktop hides a keyboard nobody asked for: how soon it checks again, and how often at
 * most.
 */
internal const val UNASKED_KEYBOARD_RECHECK_MILLIS = 250L
internal const val UNASKED_KEYBOARD_RECHECKS = 4

/**
 * Whether the user asked for the soft keyboard. Focus changes never open it; while requested it
 * follows the focused terminal. A hide that outlasts the grace period for the target it was shown
 * on is the user's own dismissal (Back or the keyboard's hide), so the request ends. A handoff to
 * another target, or any interruption (no target for a while, the window losing focus, a route over
 * the desktop), is not: only a hide after the keyboard is seen open again counts.
 */
@Stable
internal class SoftKeyboardRequest(requested: Boolean = false) {
    var requested by mutableStateOf(requested)
        private set

    /** The input target the requested keyboard was last seen open for. */
    private var shown: Any? = null

    fun set(open: Boolean) {
        requested = open
        shown = null
    }

    /** True when the requested keyboard just hid for the target it was open on. */
    fun observe(target: Any?, imeVisible: Boolean): Boolean {
        if (target != shown) shown = null
        if (!requested || target == null) return false
        if (imeVisible) shown = target
        return !imeVisible && shown == target
    }

    /** Home, a dialog or the notification shade takes the window's focus: an interruption. */
    fun windowFocus(focused: Boolean) {
        if (!focused) interrupted()
    }

    /**
     * The keyboard went for something other than the user's hide: it is asked for until seen open
     * again.
     */
    fun interrupted() {
        shown = null
    }

    /** Called once [observe]'s hide has lasted [IME_DISMISS_GRACE_MILLIS] for the same target. */
    fun dismissed(target: Any?) {
        if (shown != null && shown == target) set(false)
    }
}
