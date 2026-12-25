package com.tntmux.core.workspace

import com.tntmux.core.model.MAX_TILE_LABEL
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.host
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ConnectionCatalogTest {
    @Test
    fun anExistingTileIsFoundByPhysicalWindowAndServerGenerationOnly() {
        val generation = SessionTargetIdentity(1u, 2u, 3u)
        val tile = SavedTile("a", host().id, host().connectionFingerprint(), 42u, generation, 5u)
        val saved =
            SavedCollection(tiles = listOf(tile, tile.copy(id = "pending", windowId = null)))
        assertSame(tile, saved.tileFor(host().id, generation, 5u))
        // A linked window in another session of the same server is the same physical window.
        assertSame(tile, saved.tileFor(host().id, generation.copy(sessionCreated = 99u), 5u))
        assertNull(saved.tileFor(host().id, generation, 6u))
        assertNull(saved.tileFor("other", generation, 5u))
        assertNull(saved.tileFor(host().id, generation.copy(serverPid = 9u), 5u))
        assertNull(saved.tileFor(host().id, generation.copy(serverStarted = 9u), 5u))
    }

    @Test
    fun tileLabelsAreShortDisplaySafeAndBlankClears() {
        assertNull(tileLabelProblem("api"))
        assertNull("Blank clears the label", tileLabelProblem("   "))
        assertNull(
            "Surrounding spaces are trimmed",
            tileLabelProblem(" " + "x".repeat(MAX_TILE_LABEL) + " "),
        )
        assertEquals(
            "Use at most $MAX_TILE_LABEL characters.",
            tileLabelProblem("x".repeat(MAX_TILE_LABEL + 1)),
        )
        assertEquals("Use printable characters only.", tileLabelProblem("bell\u0007"))
        val labelled =
            SavedCollection(
                tiles =
                    listOf(
                        SavedTile(
                            "a",
                            host().id,
                            host().connectionFingerprint(),
                            1u,
                            SessionTargetIdentity(1u, 2u, 3u),
                            2u,
                            label = "api",
                        ),
                    ),
            )
        assertEquals("api", labelled.labelOf("a"))
        assertNull("A tile closed meanwhile has none", labelled.labelOf("gone"))
    }
}
