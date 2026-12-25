package com.tntmux.core.workspace

import com.tntmux.core.model.CollectionCodec
import com.tntmux.core.model.CollectionDocument
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.testing.CollectionFixture
import com.tntmux.core.testing.twoTileCollection
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CollectionLayoutTest {
    @Test
    fun layoutCameraAndFullscreenAreDurableAndNeverTouchControllersOrRemoteGeometry() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.owner.foregroundEntry()
        runCurrent()
        val a = f.owner.controller("a")!!
        val b = f.owner.controller("b")!!
        val frames = listOf(a.frame.value, b.frame.value)
        val snapshotsBefore = f.raw.connections.map { it.snapshotCalls }
        val bounds = TileRect(-200f, 100f, 900f, 600f)
        val camera = DesktopViewport(-300f, 70f, .4f)
        assertTrue(f.owner.setBounds("a", bounds, null).also { runCurrent() }.await())
        assertTrue(f.owner.setViewport(camera).also { runCurrent() }.await())
        val writesBeforeAtomic = f.repo.writes
        val pannedBounds = TileRect(-120f, 140f, 900f, 600f)
        val pannedCamera = DesktopViewport(-220f, 110f, .4f)
        assertTrue(
            f.owner.setBounds("a", pannedBounds, pannedCamera).also { runCurrent() }.await(),
        )
        assertEquals(writesBeforeAtomic + 1, f.repo.writes)
        assertEquals(pannedBounds, f.repo.saved.tiles.first { it.id == "a" }.bounds)
        assertEquals(pannedCamera, f.repo.saved.viewport)
        assertTrue(f.owner.setBounds("a", bounds, camera).also { runCurrent() }.await())
        assertTrue(f.owner.fullscreen("b").also { runCurrent() }.await())
        assertEquals("b", f.repo.saved.fullscreenTileId)
        assertTrue(f.owner.fullscreen(null).also { runCurrent() }.await())
        assertTrue(f.owner.clearFocus().also { runCurrent() }.await())
        assertNull(f.repo.saved.focusedTileId)
        f.owner.focus("a")
        runCurrent()
        assertEquals(listOf("b", "a"), f.repo.saved.tiles.map { it.id })
        assertEquals(bounds, f.repo.saved.tiles.last().bounds)
        assertEquals(camera, f.repo.saved.viewport)
        assertEquals(frames, listOf(a.frame.value, b.frame.value))
        assertSame(a, f.owner.controller("a"))
        assertSame(b, f.owner.controller("b"))
        assertEquals(2, f.raw.openCalls)
        assertEquals(listOf(1, 1), f.raw.connections.map { it.windowSizes.size })
        assertEquals(listOf(0, 0), f.raw.connections.map { it.detaches })
        assertEquals(snapshotsBefore, f.raw.connections.map { it.snapshotCalls })
        val saved = f.repo.saved
        assertEquals(saved, CollectionDocument.decode(CollectionCodec.encode(saved)).layout)
        f.finish()
    }

    @Test
    fun failedOrRevokedEditsLeaveCommittedDesktopIntactAndVisibleError() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.owner.foregroundEntry()
        runCurrent()
        val initial = f.repo.saved
        f.repo.writeFailure = IOException("disk full")
        assertFalse(f.owner.setBounds("a", TileRect(50f, 60f), null).also { runCurrent() }.await())
        assertEquals(initial, f.repo.saved)
        assertEquals("disk full", f.owner.state.value.error)
        f.repo.writeFailure = null
        assertFalse(f.owner.setBounds("missing", TileRect(), null).also { runCurrent() }.await())
        assertFalse(f.owner.fullscreen("missing").also { runCurrent() }.await())
        f.repo.gateOnWrite = f.repo.writes + 1
        f.repo.writeGate = CompletableDeferred()
        f.owner.setLabel("b", "Label")
        runCurrent()
        val pending = f.owner.setBounds("b", TileRect(-400f, -300f), null)
        val camera = f.owner.setViewport(DesktopViewport(100f, 300f))
        val full = f.owner.fullscreen("b")
        f.owner.exit()
        runCurrent()
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertFalse(pending.await())
        assertFalse(camera.await())
        assertFalse(full.await())
        assertFalse(f.repo.saved.autoResume)
        assertEquals(initial.tiles.map { it.bounds }, f.repo.saved.tiles.map { it.bounds })
        assertNull(f.repo.saved.fullscreenTileId)
    }

    @Test
    fun closingAndLeavingFullscreenClearOnlyTheFullscreenPresentation() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        // Nothing is fullscreen before the workspace loads, nor can be; the tile menu's text step
        // reaches no tile either.
        f.owner.scaleFullscreen("b", 2f)
        f.owner.stepText("b", true)
        assertEquals(emptyMap<String, Float>(), f.owner.state.value.fullscreenScales)
        assertFalse(f.owner.fullscreen("b").also { runCurrent() }.await())
        assertEquals("Load the workspace first", f.owner.state.value.error)
        f.owner.foregroundEntry()
        runCurrent()
        // Every way out of fullscreen also returns that tile's fitted grid to its saved one.
        fun present(id: String) =
            f.owner.controller(id)!!.apply { presentGrid(TerminalGrid(100, 30)) }
        // What a tile shows once its sizing settles: its fit while it presents one, else its saved
        // grid.
        val saved = TerminalGrid(80, 24)
        fun shown(tile: TerminalController): TerminalGrid {
            advanceTimeBy(500)
            runCurrent()
            return tile.frame.value!!.grid
        }
        // So does every tile's pinched fullscreen scale.
        fun scales() = f.owner.state.value.fullscreenScales
        f.owner.fullscreen("b")
        runCurrent()
        val b = present("b")
        f.owner.scaleFullscreen("b", 2f)
        assertEquals(mapOf("b" to 2f), scales())
        f.owner.setViewport(DesktopViewport(10f, 20f), true)
        runCurrent()
        assertNull(f.repo.saved.fullscreenTileId)
        assertEquals(saved, shown(b))
        assertEquals(emptyMap<String, Float>(), scales())
        f.owner.scaleFullscreen("b", 2f)
        assertEquals("only while fullscreen", emptyMap<String, Float>(), scales())
        f.owner.fullscreen("b")
        runCurrent()
        present("b")
        f.owner.scaleFullscreen("b", 3f)
        // A failed save keeps fullscreen, the fit, and the scale.
        f.repo.writeFailure = java.io.IOException("disk full")
        f.owner.fullscreen(null)
        runCurrent()
        assertEquals("b", f.repo.saved.fullscreenTileId)
        assertEquals(mapOf("b" to 3f), scales())
        assertEquals(TerminalGrid(100, 30), shown(b))
        f.repo.writeFailure = null
        f.owner.clearFocus()
        runCurrent()
        assertNull(f.repo.saved.fullscreenTileId)
        assertEquals(saved, shown(b))
        // A neighbour pre-sized beside the fullscreen tile is restored with it, and only once it
        // leaves the set.
        f.owner.fullscreen("b")
        runCurrent()
        present("b")
        val neighbour = present("a")
        assertEquals(setOf("a", "b"), f.repo.saved.fullscreenPresentationSet())
        f.owner.scaleFullscreen("b", .1f)
        f.owner.scaleFullscreen("a", 3f)
        f.owner.scaleFullscreen("a", 3f)
        assertEquals("from a quarter to four times", mapOf("b" to .25f, "a" to 4f), scales())
        f.owner.fullscreen("a")
        runCurrent()
        assertEquals(TerminalGrid(100, 30), shown(neighbour))
        assertEquals(TerminalGrid(100, 30), shown(b))
        assertEquals("fullscreen goes on, and so do they", mapOf("b" to .25f, "a" to 4f), scales())
        f.owner.fullscreen(null)
        runCurrent()
        assertEquals(saved, shown(b))
        assertEquals(saved, shown(neighbour))
        assertEquals(emptyMap<String, Float>(), scales())
        // Fullscreen ending and starting again between two of the desktop's frames still ends them.
        f.owner.fullscreen("b")
        runCurrent()
        f.owner.scaleFullscreen("b", 2f)
        f.owner.fullscreen(null)
        f.owner.fullscreen("b")
        runCurrent()
        assertEquals("b", f.repo.saved.fullscreenTileId)
        assertEquals(emptyMap<String, Float>(), scales())
        f.owner.fullscreen(null)
        runCurrent()
        // Fullscreen on another tile leaves the untouched tile's grid alone, and a closed tile's
        // scale goes with it.
        f.owner.fullscreen("b")
        runCurrent()
        f.owner.scaleFullscreen("a", 2f)
        f.owner.scaleFullscreen("b", 2f)
        f.owner.closeTile("a")
        runCurrent()
        assertEquals("b", f.repo.saved.fullscreenTileId)
        assertEquals(mapOf("b" to 2f), scales())
        f.owner.closeTile("b")
        runCurrent()
        assertNull(f.repo.saved.fullscreenTileId)
        assertNull(f.repo.saved.focusedTileId)
        assertTrue(f.repo.saved.tiles.isEmpty())
        f.finish()
    }
}
