package com.tntmux.core.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedHostConnectionSettingsTest {
    @Test
    fun connectionSettingsIgnoreOnlyPresentationMetadata() {
        val hostStateHost = SavedHost("saved-host", "Saved", "saved-host", user = "user")
        val tile =
            SavedTile(
                "tile",
                hostStateHost.id,
                hostStateHost.connectionFingerprint(),
                1u,
                SessionTargetIdentity(1u, 2u, 3u),
            )
        assertTrue(tile.matchesHost(hostStateHost))
        assertTrue(
            tile.matchesHost(
                hostStateHost.copy(displayName = "Renamed", favorite = true, barColor = "#112233"),
            ),
        )
        assertTrue(hostStateHost.hasSameConnectionSettings(hostStateHost))
        assertTrue(
            hostStateHost.hasSameConnectionSettings(
                hostStateHost.copy(displayName = "Renamed", favorite = true),
            ),
        )
        val connectionEdits =
            listOf(
                hostStateHost.copy(id = "replacement"),
                hostStateHost.copy(address = "replacement.tail"),
                hostStateHost.copy(port = 2222),
                hostStateHost.copy(user = "other"),
                hostStateHost.copy(authFlavor = AuthFlavor.PASSWORD),
                hostStateHost.copy(passwordSaved = true),
                hostStateHost.copy(keyId = "key-0123456789abcdef"),
            )
        for (edited in connectionEdits) {
            assertFalse(
                "Connection edit must invalidate: $edited",
                hostStateHost.hasSameConnectionSettings(edited),
            )
            assertFalse(edited.hasSameConnectionSettings(hostStateHost))
            assertFalse(tile.matchesHost(edited))
        }
    }
}
