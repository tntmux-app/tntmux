package com.tntmux.feature.desktop

import android.graphics.drawable.ColorDrawable
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import androidx.activity.compose.setContent
import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SavedKeyBinding
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.testing.DesktopComposeHostTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@LooperMode(LooperMode.Mode.PAUSED)
class DesktopUiOwnershipTest : DesktopComposeHostTest() {
    @Test
    fun desktopChromeUsesTheSystemColorScheme() {
        val fixture = SavedWorkspaceFixture(desktopCollection())
        fun colors(qualifier: String): List<Int> = compose.runOnUiThread {
            RuntimeEnvironment.setQualifiers(qualifier)
            val desktop = testDesktopView(activity.get(), fixture.owner)
            try {
                fun color(view: View) = (view.background as ColorDrawable).color
                val alerts = desktop.alertsStrip
                listOf(
                    color(desktop.extraKeysRow),
                    color(alerts.getChildAt(0)),
                    color(alerts.getChildAt(1)),
                )
            } finally {
                desktop.release()
            }
        }
        fun expected(palette: DesktopPalette) =
            listOf(palette.surfaceContainerHigh, palette.errorContainer, palette.surface)
        try {
            assertEquals(expected(DesktopPalette.LIGHT), colors("+notnight"))
            assertEquals(expected(DesktopPalette.DARK), colors("+night"))
        } finally {
            compose.runOnUiThread {
                RuntimeEnvironment.setQualifiers("+notnight")
                fixture.close()
            }
        }
    }

    @Test
    fun aCoveringEditorOrHiddenDesktopLetsHardwareKeysPassThrough() {
        val fixture =
            SavedWorkspaceFixture(
                desktopCollection(),
                preferences =
                    SavedPreferences(
                        keysWithoutKeyboard = false,
                        keyBindings =
                            listOf(
                                SavedKeyBinding(KeyEvent.KEYCODE_K, SHORTCUT_CTRL, "keyboard"),
                            ),
                    ),
            )
        val desktop = compose.runOnUiThread {
            val window = activity.get()
            val view = testDesktopView(window, fixture.owner)
            window.setContentView(
                FrameLayout(window).apply {
                    addView(view, FrameLayout.LayoutParams(400, 302))
                },
            )
            view.shown = true
            fixture.owner.foregroundEntry(deliberate = false)
            view
        }
        val key =
            KeyEvent(
                0,
                0,
                KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_K,
                0,
                KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON,
            )
        try {
            compose.waitUntil(3_000) { fixture.owner.state.value.saved != null }
            compose.runOnUiThread {
                desktop.popups.keyEditor = true
                assertTrue(desktop.popups.open)
                assertFalse(desktop.shortcut(key))
                desktop.popups.keyEditor = false
                assertTrue(desktop.shortcut(key))
                desktop.shown = false
                assertFalse(desktop.shortcut(key))
                desktop.shown = true
                assertTrue(desktop.shortcut(key))
            }
        } finally {
            compose.runOnUiThread {
                desktop.release()
                activity.get().setContent {}
                fixture.close()
            }
        }
    }
}
