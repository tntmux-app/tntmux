package com.tntmux.feature.hosts

import androidx.compose.runtime.Composable

/** The key picker that app composition supplies to the host editor. */
interface HostKeyPicker {
    @Composable
    fun show(
        chosen: String?,
        error: String?,
        enabled: Boolean,
        onChoose: (String) -> Unit,
    )
}
