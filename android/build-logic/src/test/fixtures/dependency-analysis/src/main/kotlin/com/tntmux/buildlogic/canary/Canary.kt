package com.tntmux.buildlogic.canary

import android.view.KeyEvent
import org.junit.Assert.assertTrue

fun checkEnterKey(event: KeyEvent) {
    assertTrue(event.keyCode == KeyEvent.KEYCODE_ENTER)
}
