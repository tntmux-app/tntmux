package com.tntmux.feature.hostkeys

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tntmux.core.connections.HostKeyFailureState
import com.tntmux.core.connections.TrustPromptState
import com.tntmux.core.connections.signInSite
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.R as UiR

@Composable
fun TrustPromptDialog(
    state: TrustPromptState,
    onAccept: () -> Unit,
    onCancel: () -> Unit,
) {
    val contact = state.contact
    AppDialog(
        onDismissRequest = {},
        title = {
            Text(
                if (state.isAlgorithmWarning)
                    stringResource(R.string.hostkeys_host_key_type_warning)
                else stringResource(R.string.hostkeys_first_connection),
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.isAlgorithmWarning) {
                    Text(
                        stringResource(
                            R.string.hostkeys_algorithm_warning,
                            contact.knownOtherAlgorithms.joinToString(),
                            contact.algorithm,
                        ),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(stringResource(R.string.hostkeys_host_label, contact.host))
                Text(stringResource(R.string.hostkeys_port_label, contact.port))
                Text(stringResource(R.string.hostkeys_key_type, contact.algorithm))
                Text(stringResource(R.string.hostkeys_fingerprint, contact.fingerprintSha256))
                Text(
                    stringResource(R.string.hostkeys_verify_fingerprint),
                )
            }
        },
        confirmButton = {
            Button(onClick = onAccept) { Text(stringResource(R.string.hostkeys_pin_connect)) }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(UiR.string.cancel)) }
        },
    )
}

@Composable
fun HostKeyHardFail(
    state: HostKeyFailureState,
    onBack: () -> Unit,
    onHostSettings: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            if (state.revoked) stringResource(R.string.hostkeys_revoked_host_key)
            else stringResource(R.string.hostkeys_host_key_mismatch),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.error,
        )
        Text(
            stringResource(R.string.hostkeys_host_and_port, state.host, state.port),
            modifier = Modifier.padding(top = 12.dp),
        )
        Text(stringResource(R.string.hostkeys_key_type, state.algorithm))
        if (state.expected.isNotEmpty())
            Text(stringResource(R.string.hostkeys_pinned_key, state.expected.joinToString()))
        Text(stringResource(R.string.hostkeys_presented_key, state.presented))
        Text(
            if (state.revoked) {
                stringResource(R.string.hostkeys_revoked_reason)
            } else {
                stringResource(R.string.hostkeys_changed_reason)
            },
            modifier = Modifier.padding(vertical = 12.dp),
        )
        Row {
            TextButton(onClick = onBack) { Text(stringResource(UiR.string.back)) }
            TextButton(onClick = onHostSettings) {
                Text(stringResource(UiR.string.host_key_settings))
            }
        }
    }
}

/** Its own line under the status, so a narrow tile's button row never clips it. */
@Composable
fun SignInPrompt(url: String, modifier: Modifier = Modifier) {
    Column(
        modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(UiR.string.tailscale_sign_in, signInSite(url)))
        Button(onClick = openAction(LocalUriHandler.current, url)) {
            Text(stringResource(R.string.hostkeys_sign_in))
        }
    }
}

// With no app able to open the link, Compose throws; the tile keeps waiting instead.
private fun openAction(uriHandler: UriHandler, url: String): () -> Unit = {
    runCatching { uriHandler.openUri(url) }
}
