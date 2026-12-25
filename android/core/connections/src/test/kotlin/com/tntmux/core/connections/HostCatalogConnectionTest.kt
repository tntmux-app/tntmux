package com.tntmux.core.connections

import com.tntmux.core.data.HostCatalogCodec
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.SavedHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class HostCatalogConnectionTest {
    @Test
    fun aHostSavedWithAnIdentityFileNeedsAnImportedKeyBeforeConnecting() {
        val stored =
            """
            {"schema":1,"hosts":[
              {"id":"x","displayName":"X","address":"x","user":"tntmux","authFlavor":"IDENTITY_FILE","identityFile":"/keys/id","favorite":true},
              {"id":"y","displayName":"Y","address":"y","user":"tntmux","authFlavor":"PASSWORD","passwordSaved":true}
            ]}
            """
                .trimIndent()
                .encodeToByteArray()
        val catalog = HostCatalogCodec.decode(stored)
        assertEquals(
            listOf(
                SavedHost(
                    "x",
                    "X",
                    "x",
                    user = "tntmux",
                    authFlavor = AuthFlavor.SSH_KEY,
                    favorite = true,
                ),
                SavedHost(
                    "y",
                    "Y",
                    "y",
                    user = "tntmux",
                    authFlavor = AuthFlavor.PASSWORD,
                    passwordSaved = true,
                ),
            ),
            catalog.hosts,
        )
        val decodedHost = catalog.hosts.first()
        val failure =
            assertThrows(UnusableHostSettings::class.java) { decodedHost.toCoreHostConfig() }
        assertEquals("Choose an SSH key for this host", failure.message)
        assertFalse(HostCatalogCodec.encode(catalog).decodeToString().contains("IDENTITY_FILE"))
    }
}
