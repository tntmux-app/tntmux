package com.tntmux.feature.desktop

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import com.tntmux.core.connections.HostKeyFailureState
import com.tntmux.core.connections.TrustPromptState
import com.tntmux.core.ui.HostTrustUi
import com.tntmux.core.ui.signInMessage

/** Supplies the panel slots that desktop tests drive through touches and accessibility. */
internal val desktopTestPanels = desktopTestPanels { _, _, _ -> error("Unexpected trust prompt") }

internal fun desktopTestPanels(
    showFirstContact: @Composable (TrustPromptState, () -> Unit, () -> Unit) -> Unit,
) =
    DesktopPanels(
        extraKeys = { _, _, close ->
            Text("Extra keys editor")
            Button(onClick = close) { Text("Cancel") }
        },
        trust =
            object : HostTrustUi {
                @Composable
                override fun firstContact(
                    state: TrustPromptState,
                    onAccept: () -> Unit,
                    onCancel: () -> Unit,
                ) {
                    showFirstContact(state, onAccept, onCancel)
                }

                @Composable
                override fun hardFailure(
                    state: HostKeyFailureState,
                    onBack: () -> Unit,
                    onHostSettings: () -> Unit,
                ) {
                    error("Unexpected host key failure")
                }

                @Composable
                override fun signIn(url: String, modifier: Modifier) {
                    val uri = LocalUriHandler.current
                    Text(LocalResources.current.signInMessage(url), modifier)
                    Button(onClick = { uri.openUri(url) }) { Text("Sign in") }
                }
            },
    )
