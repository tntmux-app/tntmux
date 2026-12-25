package com.tntmux.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.tntmux.core.connections.HostKeyFailureState
import com.tntmux.core.connections.TrustPromptState

interface HostTrustUi {
    @Composable
    fun firstContact(state: TrustPromptState, onAccept: () -> Unit, onCancel: () -> Unit)

    @Composable
    fun hardFailure(state: HostKeyFailureState, onBack: () -> Unit, onHostSettings: () -> Unit)

    @Composable fun signIn(url: String, modifier: Modifier)
}
