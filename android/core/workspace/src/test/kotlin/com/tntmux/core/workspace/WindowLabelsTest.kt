package com.tntmux.core.workspace

import com.tntmux.core.connections.TerminalWindow
import com.tntmux.core.connections.displayTitle
import com.tntmux.core.connections.windowLabels
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.testing.FakeTerminalEngine
import com.tntmux.core.testing.snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowLabelsTest {
    @Test
    fun namesFallBackToShellTitleThenHostnameWithoutLeakingRoutingIds() {
        assertEquals("editor", displayTitle(" editor ", "shell", "host"))
        assertEquals("project ~/src", displayTitle(" \t", " project ~/src ", "host"))
        assertEquals("remote.tail", displayTitle("", " ", "remote.tail"))
        assertEquals("", displayTitle("", "", ""))
        val windows =
            listOf(
                TerminalWindow(913u, "work"),
                TerminalWindow(619u, shellTitle = "build"),
                TerminalWindow(815u),
            )
        assertEquals(
            mapOf(913uL to "work", 619uL to "build", 815uL to "remote.tail"),
            windowLabels(windows, "remote.tail"),
        )
        assertTrue(windowLabels(emptyList(), "host").isEmpty())
    }

    @Test
    fun paneLabelsUseSnapshotTitlesUntilLiveMetadataOverridesOrClearsThem() {
        val pane = snapshot().windows.single().panes.single()
        val engine = FakeTerminalEngine()
        val frame =
            TerminalWindowFrame(
                2u,
                TerminalGrid(80, 24),
                listOf(
                    TerminalPane(pane.copy(id = 7u, title = "shell"), engine),
                    TerminalPane(pane.copy(id = 8u, title = "shell"), engine),
                    TerminalPane(pane.copy(id = 9u, title = ""), engine),
                    TerminalPane(pane.copy(id = 10u, title = "Pane (1)"), engine),
                ),
            )
        val baseline =
            mapOf(7uL to "shell (1)", 8uL to "shell (2)", 9uL to "Pane", 10uL to "Pane (1)")
        assertEquals(baseline, paneLabels(frame, "Pane"))
        assertEquals(baseline, paneLabels(frame.copy(panes = frame.panes.reversed()), "Pane"))
        assertEquals(
            mapOf(7uL to "editor", 8uL to "Pane (2)", 9uL to "Pane (3)", 10uL to "Pane (1)"),
            paneLabels(
                frame,
                "Pane",
                mapOf(7uL to "editor", 8uL to "", 999uL to "not a visible pane"),
            ),
        )
        assertEquals(
            "shell",
            frame.panes[1].snapshot.title,
        ) // Names update without replacing terminal snapshots.
        assertTrue(paneLabels(frame.copy(panes = emptyList()), "Pane").isEmpty())
    }

    @Test
    fun duplicateAnnotationsAreDeterministicIndependentOfCatalogFocusAndStackOrder() {
        val windows =
            listOf(
                TerminalWindow(920u, "bash"),
                TerminalWindow(811u, "bash"),
                TerminalWindow(1012u, "editor"),
            )
        val labels = mapOf(811uL to "bash (1)", 920uL to "bash (2)", 1012uL to "editor")
        assertEquals(labels, windowLabels(windows, "host"))
        assertEquals(labels, windowLabels(windows.reversed(), "host"))
        assertEquals(
            "renamed",
            windowLabels(
                windows.map { if (it.id == 920uL) it.copy(name = "renamed") else it },
                "host",
            )[920u],
        )
    }

    // One title shape everywhere, the host always beside it, so only identical titles on the
    // same host need an ordinal; labels make titles distinct.
    @Test
    fun crossHostAndSessionDuplicatesGetMeaningfulContextAndOnlyThenAnOrdinal() {
        val tiles =
            listOf(
                TileLabel("c", "work", "two"),
                TileLabel("b", "work", "one"),
                TileLabel("a", "work", "one"),
                TileLabel("d", "unique", "three"),
                TileLabel("e", "work", "one", "api"),
            )
        val labels =
            mapOf(
                "a" to "work (1)",
                "b" to "work (2)",
                "c" to "work",
                "d" to "unique",
                "e" to "api · work",
            )
        assertEquals(labels, tileLabels(tiles))
        assertEquals(labels, tileLabels(tiles.reversed()))
        assertEquals("api · work", TileLabel("e", "work", "one", "api").title)
        assertEquals(
            "A blank window keeps its label",
            "api",
            TileLabel("x", " ", "one", "api").title,
        )
        assertEquals("Nothing else falls back to the host", "one", TileLabel("x", "", "one").title)
        assertEquals(
            mapOf("x" to "host (1)", "y" to "host (2)"),
            tileLabels(listOf(TileLabel("y", "host", "host"), TileLabel("x", "host", "host"))),
        )
        assertTrue(tileLabels(emptyList()).isEmpty())
        // The host beside a title is the catalog's name for it, else its address.
        val saved = com.tntmux.core.model.SavedHost("h", "", "10.0.0.5")
        assertEquals("Laptop", friendlyHostName(saved.copy(displayName = "Laptop")))
        assertEquals("10.0.0.5", friendlyHostName(saved.copy(displayName = " ")))
    }

    @Test
    fun literalOrdinalAndContextNamesCannotCollideWithGeneratedAnnotations() {
        val windows =
            listOf(
                TerminalWindow(1u, "bash"),
                TerminalWindow(2u, "bash"),
                TerminalWindow(3u, "bash (1)"),
                TerminalWindow(4u, "bash (2)"),
            )
        assertEquals(
            mapOf(1uL to "bash (3)", 2uL to "bash (4)", 3uL to "bash (1)", 4uL to "bash (2)"),
            windowLabels(windows, "host"),
        )
        val tiles =
            listOf(
                TileLabel("a", "work", "host"),
                TileLabel("b", "work", "host"),
                TileLabel("c", "work (1)", "host"),
                TileLabel("d", "(1)", "host", "work"),
            )
        val labels = tileLabels(tiles)
        assertEquals(4, labels.values.toSet().size)
        assertEquals("work (2)", labels["a"])
        assertEquals("work (3)", labels["b"])
        assertEquals("work (1)", labels["c"])
        assertEquals("work · (1)", labels["d"])
        assertEquals(labels, tileLabels(tiles.reversed()))
    }
}
