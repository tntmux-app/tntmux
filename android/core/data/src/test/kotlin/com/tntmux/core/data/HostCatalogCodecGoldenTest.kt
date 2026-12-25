package com.tntmux.core.data

import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedHost
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Captured before extracting the host records; every auth flavor and optional field is represented.
 */
class HostCatalogCodecGoldenTest {
    @Test
    fun theHostCatalogKeepsItsExactStoredBytes() {
        val expected =
            HostCatalog(
                hosts =
                    listOf(
                        SavedHost(
                            "host-key",
                            "Alpha ✓",
                            "key.example.invalid",
                            2222,
                            "tester",
                            AuthFlavor.SSH_KEY,
                            favorite = true,
                            barColor = "#5D86CF",
                            keyId = "key-1",
                        ),
                        SavedHost(
                            "host-password",
                            "Beta",
                            "password.example.invalid",
                            user = "tester",
                            authFlavor = AuthFlavor.PASSWORD,
                            passwordSaved = true,
                        ),
                        SavedHost(
                            "host-tailscale",
                            "Gamma",
                            "tailscale.example.invalid",
                            user = "tester",
                        ),
                    ),
            )
        val bytes =
            requireNotNull(javaClass.getResourceAsStream("/host-catalog-v1.json")).use {
                it.readBytes()
            }
        assertEquals(expected, HostCatalogCodec.decode(bytes))
        assertArrayEquals(bytes, HostCatalogCodec.encode(expected))
        assertArrayEquals(bytes, HostCatalogCodec.encode(HostCatalogCodec.decode(bytes)))
        assertArrayEquals(
            bytes,
            HostCatalogCodec.encode(expected.copy(hosts = expected.hosts.reversed())),
        )
    }
}
