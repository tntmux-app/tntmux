package com.tntmux

import com.tntmux.core.keyvault.DeviceKeyInfo
import com.tntmux.feature.hosts.HostsUiState

internal data class SshKeysInputs(val keyUses: Map<String, Int>?, val deviceKey: DeviceKeyInfo?)

/** A missing catalog keeps key use unknown; a loaded catalog can prove a key unused. */
internal fun sshKeysInputs(hostsState: HostsUiState): SshKeysInputs {
    val ready = hostsState as? HostsUiState.Ready
    return SshKeysInputs(
        keyUses = ready?.hosts?.mapNotNull { it.keyId }?.groupingBy { it }?.eachCount(),
        deviceKey = ready?.deviceKey,
    )
}
