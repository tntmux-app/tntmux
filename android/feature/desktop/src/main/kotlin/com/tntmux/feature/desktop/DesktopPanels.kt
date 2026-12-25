package com.tntmux.feature.desktop

import androidx.compose.runtime.Composable
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.ui.HostTrustUi
import com.tntmux.core.workspace.SettingsRepository

class DesktopPanels(
    val extraKeys: @Composable (SettingsRepository, SavedPreferences, () -> Unit) -> Unit,
    val trust: HostTrustUi,
)
