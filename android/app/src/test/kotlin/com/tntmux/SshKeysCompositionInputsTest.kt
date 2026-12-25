package com.tntmux

import com.tntmux.core.keyvault.DeviceKeyInfo
import com.tntmux.core.keyvault.KeyStorage
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.SavedHost
import com.tntmux.feature.hosts.HostsUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SshKeysCompositionInputsTest {
    @Test
    fun keyUseCountsAndDeviceKeyDetailsFollowTheHostCatalog() {
        val loading = sshKeysInputs(HostsUiState.Loading)
        assertNull(loading.keyUses)
        assertNull(loading.deviceKey)

        val empty = sshKeysInputs(HostsUiState.Ready(emptyList(), emptyList(), false))
        assertEquals(emptyMap<String, Int>(), empty.keyUses)
        assertNull(empty.deviceKey)

        val host = SavedHost("one", "One", "one.test", user = "user")
        fun keyHost(id: String, keyId: String) =
            host.copy(id = id, authFlavor = AuthFlavor.SSH_KEY, keyId = keyId)
        val hosts =
            listOf(keyHost("a", "key-a"), keyHost("b", "key-a"), keyHost("c", "key-z"), host)
        val deviceKey = DeviceKeyInfo("SHA256:device", KeyStorage.KEYSTORE)
        val ready =
            sshKeysInputs(HostsUiState.Ready(hosts, emptyList(), false, deviceKey = deviceKey))
        assertEquals(mapOf("key-a" to 2, "key-z" to 1), ready.keyUses)
        assertEquals(deviceKey, ready.deviceKey)
    }
}
