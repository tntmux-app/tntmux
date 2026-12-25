package com.tntmux.core.ui

import android.view.KeyEvent
import com.tntmux.core.input.SHORTCUT_ALT
import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SHORTCUT_META
import com.tntmux.core.input.SHORTCUT_SHIFT

/**
 * A key event's Ctrl, Alt, Shift and Meta, from its meta state, as a shortcut's modifiers. The
 * right Alt alone types characters (AltGr, as termlib takes it), so it is no shortcut's Alt.
 */
fun shortcutModifiers(metaState: Int): Int =
    (if (metaState and KeyEvent.META_CTRL_ON != 0) SHORTCUT_CTRL else 0) or
        (if (
            metaState and KeyEvent.META_ALT_ON != 0 &&
                metaState and (KeyEvent.META_ALT_LEFT_ON or KeyEvent.META_ALT_RIGHT_ON) !=
                    KeyEvent.META_ALT_RIGHT_ON
        )
            SHORTCUT_ALT
        else 0) or
        (if (metaState and KeyEvent.META_SHIFT_ON != 0) SHORTCUT_SHIFT else 0) or
        (if (metaState and KeyEvent.META_META_ON != 0) SHORTCUT_META else 0)
