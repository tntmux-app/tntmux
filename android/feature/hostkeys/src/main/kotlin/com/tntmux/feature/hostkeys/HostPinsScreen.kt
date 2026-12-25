package com.tntmux.feature.hostkeys

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tntmux.core.connections.HostTrustService
import com.tntmux.core.model.SavedHost
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.ui.RouteScaffold
import com.tntmux.core.ui.described
import com.tntmux.ffi.HostPin
import kotlinx.coroutines.CoroutineScope

@Composable
fun HostPinsScreen(
    host: SavedHost,
    service: HostTrustService,
    onBack: () -> Unit,
    onDone: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    // One state per host and service. (Keys and effects as plain values: Compose then compares them
    // once, without
    // branches for its parameter bookkeeping.)
    val owner = remember(host.id to service) { HostPinsState(host, service, scope) }
    val state by owner.state.collectAsState()
    LaunchedEffect(owner, host, block = followHost(owner, host))
    DisposableEffect(owner) { onDispose { owner.close() } }
    HostPinsContent(
        // Do not display old pins during the effect handoff after a host edit.
        state = if (state.host == host) state else HostPinsUiState.Loading(host),
        onBack = onBack,
        onDone = onDone,
        onRetry = owner::reload,
        onRemove = owner::requestRemoval,
        onConfirm = owner::confirmRemoval,
        onDismiss = owner::dismissRemoval,
    )
}

@Composable
internal fun HostPinsContent(
    state: HostPinsUiState,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onRemove: (HostPin) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    onDone: (() -> Unit)? = null,
) {
    val host = state.host

    RouteScaffold(
        title = stringResource(UiR.string.host_key_settings),
        subtitle =
            stringResource(
                R.string.hostkeys_host_endpoint,
                host.displayName,
                host.address,
                host.port,
            ),
        onBack = onBack,
        onDone = onDone,
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
            when (state) {
                is HostPinsUiState.Loading ->
                    CircularProgressIndicator(
                        modifier =
                            Modifier.padding(24.dp)
                                .described(stringResource(R.string.hostkeys_loading_host_pins)),
                    )
                is HostPinsUiState.Failed -> {
                    Text(
                        stringResource(R.string.hostkeys_load_failed),
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = onRetry) { Text(stringResource(UiR.string.retry)) }
                }
                is HostPinsUiState.Ready -> {
                    if (state.removeFailed)
                        Text(
                            stringResource(R.string.hostkeys_remove_failed),
                            color = MaterialTheme.colorScheme.error,
                        )
                    if (state.removing)
                        CircularProgressIndicator(
                            modifier =
                                Modifier.described(
                                    stringResource(R.string.hostkeys_removing_host_pin),
                                ),
                        )
                    if (state.pins.isEmpty()) {
                        Text(
                            stringResource(R.string.hostkeys_no_pins),
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.pins.forEach { pin ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text(
                                        pin.algorithm,
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                    Text(pin.fingerprintSha256)
                                    Text(
                                        stringResource(R.string.hostkeys_pinned_date, pin.pinnedOn),
                                    )
                                    TextButton(
                                        onClick = removePin(onRemove, pin),
                                        enabled = !state.removing,
                                    ) {
                                        Text(stringResource(R.string.hostkeys_remove_pin_action))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val selected = (state as? HostPinsUiState.Ready)?.confirming
    if (selected != null) {
        AppDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.hostkeys_remove_this_host_pin)) },
            text = {
                Text(
                    stringResource(
                        R.string.hostkeys_confirm_pin_removal,
                        selected.algorithm,
                        selected.fingerprintSha256,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = onConfirm) {
                    Text(stringResource(R.string.hostkeys_remove_pin))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text(stringResource(UiR.string.cancel)) }
            },
        )
    }
}

private fun followHost(owner: HostPinsState, host: SavedHost): suspend CoroutineScope.() -> Unit = {
    owner.updateHost(host)
}

private fun removePin(onRemove: (HostPin) -> Unit, pin: HostPin): () -> Unit = { onRemove(pin) }
