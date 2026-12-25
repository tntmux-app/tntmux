package com.tntmux.core.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import com.tntmux.core.testing.ComposeHostTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Real Compose semantics/actions on one pinned, offline local Android runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class AppThemeTest : ComposeHostTest() {
    @Test
    fun theAppThemeFollowsTheSystemsDarkTheme() {
        // The theme that both Compose roots use, the desktop's popups included.
        val schemes = mutableMapOf<Boolean, androidx.compose.material3.ColorScheme>()
        content {
            for (night in listOf(false, true)) {
                val system =
                    android.content.res
                        .Configuration(androidx.compose.ui.platform.LocalConfiguration.current)
                        .apply {
                            uiMode =
                                (uiMode and
                                    android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
                                    if (night) android.content.res.Configuration.UI_MODE_NIGHT_YES
                                    else android.content.res.Configuration.UI_MODE_NIGHT_NO
                        }
                CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalConfiguration provides system,
                ) {
                    AppTheme { schemes[night] = MaterialTheme.colorScheme }
                }
            }
        }
        compose.runOnIdle {
            assertEquals(
                androidx.compose.material3.lightColorScheme().surface,
                schemes.getValue(false).surface,
            )
            assertEquals(
                androidx.compose.material3.darkColorScheme().surface,
                schemes.getValue(true).surface,
            )
        }
    }
}
