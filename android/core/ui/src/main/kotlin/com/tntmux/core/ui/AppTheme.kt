package com.tntmux.core.ui

import android.content.res.Configuration
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

/**
 * Every Compose root's Material theme: the dark scheme while the system's theme is dark, else the
 * light one. The desktop's chrome takes the same scheme's colors (DesktopPalette).
 */
@Composable
fun AppTheme(content: @Composable () -> Unit) =
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) APP_DARK_COLORS else APP_LIGHT_COLORS,
        content = content,
    )

// Made once: a new scheme on each recomposition would recompose everything under it.
val APP_LIGHT_COLORS = lightColorScheme()
val APP_DARK_COLORS = darkColorScheme()

/** Whether the system's night mode is on, as [isSystemInDarkTheme] reads it. */
fun Configuration.isNight(): Boolean =
    uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
