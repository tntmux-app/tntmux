package com.tntmux.feature.desktop

import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.host
import org.junit.Assert.assertEquals
import org.junit.Test

class TileNamesTest {
    @Test
    fun anOfflineTileIsNamedFromWhatWasSavedAndItsHost() {
        val tile =
            SavedTile(
                "a",
                host().id,
                host().connectionFingerprint(),
                42u,
                SessionTargetIdentity(1u, 2u, 3u),
                windowId = 2u,
                sessionName = "work",
                windowName = "editor",
            )
        val saved = SavedCollection(tiles = listOf(tile))
        assertEquals(
            "its remembered window and session, a generic host name while the catalog is unread",
            TileNames("editor", "work", "Saved host", "Saved host"),
            tileNames(saved, null, "Saved host") { null }.getValue("a"),
        )
        assertEquals(
            "its host's friendly name once read",
            TileNames("editor", "work", "Box", "Box"),
            tileNames(saved, mapOf("host-id" to host().copy(displayName = "Box")), "Saved host") {
                    null
                }
                .getValue("a"),
        )
    }
}
