package com.tntmux.core.workspace

import com.tntmux.core.connections.toCore
import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.ModifierLatch
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.model.CollectionCodec
import com.tntmux.core.model.CollectionDocument
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.testing.FakeConnection
import com.tntmux.core.testing.FakeTerminalEngine
import com.tntmux.core.testing.FakeTerminalService
import com.tntmux.core.testing.FakeTileOwner
import com.tntmux.core.testing.NoTileEnergy
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.snapshot
import com.tntmux.core.testing.tileTarget
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.ffi.BusyReason
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.PaneDivider
import com.tntmux.ffi.RejectionReason
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.SessionSnapshot
import com.tntmux.ffi.StructureEvent
import com.tntmux.ffi.StructureKind
import com.tntmux.ffi.TimeoutOperation
import com.tntmux.ffi.TntmuxException
import com.tntmux.ffi.WindowGrid
import com.tntmux.programs.Programs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WindowSizingTest {
    @Test
    fun aSlowedTilesRateReachesPaneEnginesCreatedLater() = runTest {
        val f = SizingFixture(this, split = true)
        f.controller.setOutputRate(10)
        f.controller.start()
        runCurrent()
        assertEquals(2, f.engines.size)
        assertEquals(
            "the initial engine took the rate when it was set",
            listOf<Int?>(10),
            f.engines[0].outputLimits,
        )
        assertEquals(
            "the split's second pane engine takes it when created",
            listOf<Int?>(10),
            f.engines[1].outputLimits,
        )
        f.controller.setOutputRate(null)
        assertEquals(
            listOf(listOf<Int?>(10, null), listOf<Int?>(10, null)),
            f.engines.map { it.outputLimits },
        )
        f.close()
    }

    @Test
    fun pointerDispatchKeepsReleaseOnOriginalPaneButRejectsStaleAndUnfocusedInput() = runTest {
        val f = SizingFixture(this, split = true)
        assertFalse(f.controller.dispatchMouseInput(7u, 0, byteArrayOf(1), false))
        f.controller.start()
        runCurrent()
        val generation = f.engines.first().mouseScrollState.generation
        assertFalse(f.controller.dispatchMouseInput(7u, generation - 1, byteArrayOf(1), false))
        assertFalse(f.controller.dispatchMouseInput(7u, generation, byteArrayOf(), false))
        assertFalse(f.controller.dispatchMouseInput(99u, generation, byteArrayOf(1), true))
        assertTrue(f.controller.dispatchMouseInput(7u, generation, byteArrayOf(1), false))
        runCurrent()
        f.controller.focusPane(8u)
        runCurrent()
        assertFalse(f.controller.dispatchMouseInput(7u, generation, byteArrayOf(2), false))
        assertTrue(f.controller.dispatchMouseInput(7u, generation, byteArrayOf(3), true))
        runCurrent()
        assertEquals(listOf(7uL, 7uL), f.connection.inputs.map { it.first })
        assertArrayEquals(byteArrayOf(1), f.connection.inputs.first().second)
        assertArrayEquals(byteArrayOf(3), f.connection.inputs.last().second)
        f.controller.setPaneEditMode(PaneEditMode.RESIZE)
        assertFalse(f.controller.dispatchMouseInput(8u, generation, byteArrayOf(4), false))
        assertTrue(f.controller.dispatchMouseInput(8u, generation, byteArrayOf(5), true))
        runCurrent()
        assertArrayEquals(byteArrayOf(5), f.connection.inputs.last().second)
        f.close()
        assertFalse(f.controller.dispatchMouseInput(8u, generation, byteArrayOf(6), true))
    }

    @Test
    fun pointerQueueOverflowAndAlreadyClosedRouteFailWithoutRetargeting() = runTest {
        for (release in listOf(false, true)) {
            val f = SizingFixture(this, split = true)
            f.controller.start()
            runCurrent()
            val generation = f.engines.first().mouseScrollState.generation
            assertFalse(
                f.controller.dispatchMouseInput(
                    7u,
                    generation,
                    ByteArray(INPUT_ITEM_BYTE_CAPACITY + 1),
                    release,
                ),
            )
            runCurrent()
            assertTrue(f.connection.inputs.isEmpty())
            assertFalse(f.controller.state.value is TerminalUiState.Live)
            f.close()
        }
        val f = SizingFixture(this, split = true)
        f.controller.start()
        runCurrent()
        val generation = f.engines.first().mouseScrollState.generation
        f.controller.closeRoute()
        assertFalse(f.controller.dispatchMouseInput(7u, generation + 1, byteArrayOf(1), false))
        runCurrent()
        assertTrue(f.connection.inputs.isEmpty())
        f.close()
    }

    @Test
    fun queuedMouseReleaseSurvivesEnteringPaneEditModeBehindABlockedWrite() = runTest {
        val f = SizingFixture(this, split = true)
        f.controller.start()
        runCurrent()
        val generation = f.engines.first().mouseScrollState.generation
        val gate = CompletableDeferred<Unit>()
        f.connection.sendGate = gate
        assertTrue(f.controller.dispatchMouseInput(7u, generation, byteArrayOf(1), false))
        runCurrent()
        assertTrue(f.controller.dispatchMouseInput(7u, generation, byteArrayOf(2), true))
        f.controller.setPaneEditMode(PaneEditMode.RESIZE)
        gate.complete(Unit)
        runCurrent()
        assertEquals(
            listOf(listOf<Byte>(1), listOf<Byte>(2)),
            f.connection.inputs.map { it.second.toList() },
        )
        assertEquals(listOf(7uL, 7uL), f.connection.inputs.map { it.first })
        f.close()
    }

    @Test
    fun paneEditsCannotStartOrDispatchAgainstAnUnreconciledLayout() = runTest {
        for (queued in listOf(false, true)) {
            val f = SizingFixture(this, split = true)
            f.controller.start()
            runCurrent()
            f.controller.setPaneEditMode(PaneEditMode.REARRANGE)
            val frame = f.controller.frame.value!!
            val gate = CompletableDeferred<Unit>()
            f.connection.snapshotGate = gate
            f.service.listeners.single().onResyncRequired()
            if (!queued) runCurrent()
            f.controller.swapPanes(frame, 7u, 8u)
            runCurrent()
            assertTrue(
                "No swap during reconciliation, including queued work",
                f.connection.swaps.requests.isEmpty(),
            )
            assertFalse(f.controller.paneEditUpdate.value.pending)
            f.controller.setPaneEditMode(PaneEditMode.NONE)
            f.controller.setPaneEditMode(PaneEditMode.REARRANGE)
            assertEquals(PaneEditMode.NONE, f.controller.paneEditMode.value)
            gate.complete(Unit)
            runCurrent()
            f.controller.setPaneEditMode(PaneEditMode.REARRANGE)
            f.controller.swapPanes(f.controller.frame.value!!, 7u, 8u)
            runCurrent()
            assertEquals(listOf(Triple(2uL, 7uL, 8uL)), f.connection.swaps.requests)
            assertFalse(f.controller.paneEditUpdate.value.pending)
            f.close()
        }
        val f = SizingFixture(this, split = true)
        f.controller.start()
        runCurrent()
        f.controller.setPaneEditMode(PaneEditMode.REARRANGE)
        val frame = f.controller.frame.value!!
        val screen = f.connection.snapshots.single()
        f.connection.snapshots.clear()
        f.connection.snapshots.add(
            screen.copy(windows = screen.windows.map { it.copy(layoutToken = "new layout") }),
        )
        f.service.listeners.single().onResyncRequired()
        f.controller.swapPanes(frame, 7u, 8u)
        runCurrent()
        assertEquals("new layout", f.controller.frame.value!!.layoutToken)
        assertTrue(
            "A refresh ahead of queued dispatch invalidates its frame",
            f.connection.swaps.requests.isEmpty(),
        )
        assertFalse(f.controller.paneEditUpdate.value.pending)
        f.close()
    }

    @Test
    fun aBoundSplitFocusesItsNewPaneAndAZoomKeepsFocusOutsideAnyPaneEdit() = runTest {
        // Bound actions on the focused pane (7, of panes 7 and 8).
        val f = SizingFixture(this, split = true)
        // Nothing before a window shows.
        f.controller.splitPane(beside = true)
        f.controller.zoomPane()
        runCurrent()
        assertTrue(f.connection.swaps.edits.isEmpty())
        f.controller.start()
        runCurrent()
        fun focused() = (f.controller.state.value as TerminalUiState.Live).paneId
        // A split side by side; the window comes back with its new pane, which takes focus.
        f.connection.swaps.apply = {
            val screen = f.connection.snapshots.single()
            f.connection.snapshots.clear()
            f.connection.snapshots.add(
                screen.copy(
                    windows =
                        screen.windows.map { w ->
                            w.copy(
                                layoutToken = "split three",
                                panes =
                                    w.panes + w.panes.last().copy(id = 9u, x = 60u, width = 20u),
                            )
                        },
                ),
            )
        }
        f.controller.splitPane(beside = true)
        runCurrent()
        assertEquals(listOf("split 2/7/beside"), f.connection.swaps.edits)
        assertEquals(listOf("split"), f.connection.swaps.tokens)
        assertEquals(9uL, focused())
        assertFalse(f.controller.paneEditUpdate.value.pending)
        // A zoom of the focused pane: no new pane, so no focus change.
        f.connection.swaps.apply = null
        f.controller.zoomPane()
        runCurrent()
        assertEquals("zoom 2/9", f.connection.swaps.edits.last())
        assertEquals("split three", f.connection.swaps.tokens.last())
        assertEquals(9uL, focused())
        // A split tmux took but the window shows without a new pane: focus stays.
        f.controller.splitPane(beside = true)
        runCurrent()
        assertEquals("split 2/9/beside", f.connection.swaps.edits.last())
        assertEquals(9uL, focused())
        // Not during a pane edit, whose overlay lies over the panes.
        f.controller.setPaneEditMode(PaneEditMode.REARRANGE)
        f.controller.splitPane(beside = false)
        f.controller.zoomPane()
        runCurrent()
        assertEquals(3, f.connection.swaps.edits.size)
        f.controller.setPaneEditMode(PaneEditMode.NONE)
        // A failed split says so, and focus stays (the window refreshes; nothing is replayed), even
        // on a pane that
        // appeared meanwhile.
        f.connection.swaps.failure = IllegalStateException("tmux refused the split")
        val screen = f.connection.snapshots.single()
        f.connection.snapshots.clear()
        f.connection.snapshots.add(
            screen.copy(
                windows =
                    screen.windows.map { w ->
                        w.copy(
                            layoutToken = "split four",
                            panes = w.panes + w.panes.last().copy(id = 10u, y = 12u, height = 12u),
                        )
                    },
            ),
        )
        f.controller.splitPane(beside = false)
        runCurrent()
        assertEquals(
            setOf(7uL, 8uL, 9uL, 10uL),
            f.controller.frame.value!!.panes.map { it.snapshot.id }.toSet(),
        )
        assertEquals("split 2/9/below", f.connection.swaps.edits.last())
        assertEquals("tmux refused the split", f.controller.paneEditUpdate.value.error)
        assertEquals(9uL, focused())
        // Nor while the app is in the background: its output pauses, and its frame stays shown.
        val edits = f.connection.swaps.edits.size
        f.controller.setPresentationForeground(false)
        runCurrent()
        assertNotNull(f.controller.frame.value)
        f.controller.splitPane(beside = true)
        f.controller.zoomPane()
        runCurrent()
        assertEquals(edits, f.connection.swaps.edits.size)
        f.close()
    }

    @Test
    fun aBoundSplitWhileTheGridWaitsToBeSentIsDropped() = runTest {
        // A bound action edits the layout that shows, which the resize on its way replaces.
        val f = SizingFixture(this, split = true)
        f.controller.start()
        runCurrent()
        f.controller.stepText(true)
        assertTrue(f.controller.gridUpdate.value.pending)
        f.controller.splitPane(beside = true)
        f.controller.zoomPane()
        runCurrent()
        assertTrue(f.connection.swaps.edits.isEmpty())
        assertFalse(f.controller.paneEditUpdate.value.pending)
        // Once the grid lands, the next one goes; the dropped ones are never replayed.
        advanceTimeBy(500)
        runCurrent()
        assertFalse(f.controller.gridUpdate.value.pending)
        f.controller.zoomPane()
        runCurrent()
        assertEquals(listOf("zoom 2/7"), f.connection.swaps.edits)
        f.close()
    }

    @Test
    fun paneSwapPreservesFocusGridEnginesAndReconcilesOnceWithoutReplay() = runTest {
        val f = SizingFixture(this, split = true)
        f.controller.start()
        runCurrent()
        val frame = f.controller.frame.value!!
        val engines = frame.panes.associate { it.snapshot.id to it.engine }
        f.controller.swapPanes(frame, 7u, 8u)
        assertTrue(f.connection.swaps.requests.isEmpty())
        f.controller.setPaneEditMode(PaneEditMode.REARRANGE)
        f.controller.swapPanes(frame, 7u, 7u)
        f.controller.swapPanes(frame, 99u, 8u)
        f.controller.swapPanes(frame, 7u, 99u)
        f.controller.swapPanes(frame.copy(layoutToken = "stale"), 7u, 8u)
        f.controller.swapPanes(
            frame.copy(
                panes = frame.panes.map { it.copy(snapshot = it.snapshot.copy(visible = false)) },
            ),
            7u,
            8u,
        )
        assertTrue(f.connection.swaps.requests.isEmpty())
        val gate = CompletableDeferred<Unit>()
        f.connection.swaps.gate = gate
        f.connection.swaps.apply = {
            val old = f.connection.snapshots.single()
            f.connection.snapshots.clear()
            f.connection.snapshots.add(
                old.copy(
                    windows =
                        old.windows.map { w ->
                            w.copy(
                                layoutToken = "swapped",
                                panes =
                                    w.panes.map { p ->
                                        if (p.id == 7uL) p.copy(x = 40u, width = 40u)
                                        else p.copy(x = 0u, width = 39u)
                                    },
                            )
                        },
                ),
            )
        }
        f.controller.swapPanes(frame, 7u, 8u)
        runCurrent()
        assertTrue(f.controller.paneEditUpdate.value.pending)
        f.controller.setPaneEditMode(PaneEditMode.RESIZE)
        assertEquals(PaneEditMode.REARRANGE, f.controller.paneEditMode.value)
        f.controller.resizeDivider(frame, 0u, 2)
        f.controller.swapPanes(frame, 8u, 7u)
        f.controller.stepText(true)
        f.engines.first().keyboard("blocked".encodeToByteArray())
        assertEquals(PasteRequestResult.NOT_LIVE, f.controller.paste("blocked"))
        assertTrue(f.connection.inputs.isEmpty())
        assertTrue(f.connection.dividerRequests.isEmpty())
        assertEquals(listOf(Triple(2uL, 7uL, 8uL)), f.connection.swaps.requests)
        assertEquals(listOf("split"), f.connection.swaps.tokens)
        assertEquals(frame, f.controller.frame.value)
        gate.complete(Unit)
        runCurrent()
        assertEquals(
            engines,
            f.controller.frame.value!!.panes.associate { it.snapshot.id to it.engine },
        )
        assertEquals(7uL, f.controller.binding.value!!.paneId)
        assertEquals(
            40u.toUShort(),
            f.controller.frame.value!!.panes.first { it.snapshot.id == 7uL }.snapshot.x,
        )
        assertEquals(frame.grid, f.controller.frame.value!!.grid)
        assertEquals(listOf(frame.grid), f.persisted)
        assertEquals(1, f.connection.windowSizes.size)
        f.connection.swaps.failure = IllegalStateException()
        f.controller.swapPanes(f.controller.frame.value!!, 8u, 7u)
        runCurrent()
        assertEquals("Pane swap failed", f.controller.paneEditUpdate.value.error)
        advanceTimeBy(3000)
        runCurrent()
        assertEquals(2, f.connection.swaps.requests.size)
        f.controller.setPaneEditMode(PaneEditMode.NONE)
        f.engines.first().keyboard("still pane seven".encodeToByteArray())
        runCurrent()
        assertEquals(7uL, f.connection.inputs.single().first)
        f.close()
    }

    @Test
    fun paneSwapEligibilityAndCancellationRejectUnsentAndLateWork() = runTest {
        val zoomed = SizingFixture(this, split = true)
        val screen = zoomed.connection.snapshots.single()
        zoomed.connection.snapshots.clear()
        zoomed.connection.snapshots.add(
            screen.copy(
                windows =
                    screen.windows.map { w ->
                        w.copy(panes = w.panes.map { p -> p.copy(visible = p.id == 7uL) })
                    },
            ),
        )
        zoomed.controller.start()
        runCurrent()
        zoomed.controller.setPaneEditMode(PaneEditMode.REARRANGE)
        assertEquals(
            "A tmux-zoomed window cannot enter rearrangement",
            PaneEditMode.NONE,
            zoomed.controller.paneEditMode.value,
        )
        zoomed.close()
        for (split in listOf(false, true)) {
            val f = SizingFixture(this, split = split)
            f.controller.setPaneEditMode(PaneEditMode.REARRANGE)
            assertEquals(PaneEditMode.NONE, f.controller.paneEditMode.value)
            f.controller.start()
            runCurrent()
            f.controller.setPaneEditMode(PaneEditMode.REARRANGE)
            assertEquals(
                if (split) PaneEditMode.REARRANGE else PaneEditMode.NONE,
                f.controller.paneEditMode.value,
            )
            if (split) {
                f.controller.swapPanes(f.controller.frame.value!!, 7u, 8u)
                f.controller.setPaneEditMode(PaneEditMode.NONE)
                runCurrent()
                assertTrue(f.connection.swaps.requests.isEmpty())
                f.controller.setPaneEditMode(PaneEditMode.REARRANGE)
                val gate = CompletableDeferred<Unit>()
                f.connection.swaps.gate = gate
                f.controller.swapPanes(f.controller.frame.value!!, 7u, 8u)
                runCurrent()
                f.controller.closeRoute()
                runCurrent()
                f.connection.swaps.failure = IllegalStateException("old connection")
                gate.complete(Unit)
                runCurrent()
                assertEquals(PaneEditMode.NONE, f.controller.paneEditMode.value)
                assertEquals(GridUpdateState(), f.controller.paneEditUpdate.value)
            }
            f.close()
        }
    }

    @Test
    fun aSwapTmuxRejectsSaysWhyAndRefreshesWithoutReplay() = runTest {
        val f = SizingFixture(this, split = true)
        f.controller.start()
        runCurrent()
        f.controller.setPaneEditMode(PaneEditMode.REARRANGE)
        // Another client moved the panes, so tmux refuses the swap's stale layout.
        val screen = f.connection.snapshots.single()
        f.connection.snapshots.clear()
        f.connection.snapshots.add(
            screen.copy(windows = screen.windows.map { it.copy(layoutToken = "moved") }),
        )
        f.connection.swaps.failure =
            TntmuxException.Rejected(RejectionReason.LAYOUT_CHANGED, RetryClass.FATAL, null)
        f.controller.swapPanes(f.controller.frame.value!!, 7u, 8u)
        runCurrent()
        assertEquals(
            "The pane layout changed. Refresh and try again.",
            f.controller.paneEditUpdate.value.error,
        )
        assertEquals("moved", f.controller.frame.value!!.layoutToken)
        assertEquals(1, f.connection.swaps.requests.size)
        f.close()
    }

    @Test
    fun dividerFailuresCancellationAndLateGenerationCannotLeakOrReplay() = runTest {
        val f = SizingFixture(this, split = true)
        f.controller.start()
        runCurrent()
        f.controller.setPaneEditMode(PaneEditMode.RESIZE)
        f.connection.dividerFailure = IllegalStateException()
        f.controller.resizeDivider(f.controller.frame.value!!, 0u, 1)
        runCurrent()
        assertEquals("Pane resize failed", f.controller.paneEditUpdate.value.error)
        f.connection.dividerFailure = kotlinx.coroutines.CancellationException("canceled")
        f.controller.resizeDivider(f.controller.frame.value!!, 0u, 1)
        runCurrent()
        assertFalse(f.controller.paneEditUpdate.value.pending)
        f.connection.dividerFailure = null
        val gate = CompletableDeferred<Unit>()
        f.connection.dividerGate = gate
        f.controller.resizeDivider(f.controller.frame.value!!, 0u, 1)
        runCurrent()
        f.controller.setPaneEditMode(PaneEditMode.NONE)
        f.controller.stepText(true)
        assertEquals(1, f.connection.windowSizes.size)
        f.controller.setPaneEditMode(PaneEditMode.RESIZE)
        assertEquals(
            "Pending remote edit prevents reentering",
            PaneEditMode.NONE,
            f.controller.paneEditMode.value,
        )
        f.controller.closeRoute()
        runCurrent()
        f.connection.dividerFailure = IllegalStateException("late old-connection error")
        gate.complete(Unit)
        runCurrent()
        assertEquals(GridUpdateState(), f.controller.paneEditUpdate.value)
        assertEquals(3, f.connection.dividerRequests.size)
        f.close()

        val queued = SizingFixture(this, split = true)
        queued.controller.start()
        runCurrent()
        queued.controller.setPaneEditMode(PaneEditMode.RESIZE)
        queued.controller.resizeDivider(queued.controller.frame.value!!, 0u, 1)
        queued.controller.closeRoute()
        runCurrent()
        assertTrue(queued.connection.dividerRequests.isEmpty())
        queued.close()
    }

    @Test
    fun unavailableDividerCannotBeSelectedEvenWhenAnotherBoundaryIsResizable() = runTest {
        val f = SizingFixture(this, split = true)
        val old = f.connection.snapshots.single()
        f.connection.snapshots.clear()
        f.connection.snapshots.add(
            old.copy(
                windows =
                    old.windows.map { w ->
                        w.copy(
                            dividers = w.dividers + PaneDivider(1u, false, 0u, 10u, 39u, false),
                        )
                    },
            ),
        )
        f.controller.start()
        runCurrent()
        f.controller.setPaneEditMode(PaneEditMode.RESIZE)
        f.controller.resizeDivider(f.controller.frame.value!!, 1u, 1)
        runCurrent()
        assertTrue(f.connection.dividerRequests.isEmpty())
        f.controller.focusPane(8u)
        runCurrent()
        assertEquals(PaneEditMode.NONE, f.controller.paneEditMode.value)
        f.close()
    }

    @Test
    fun dividerModeIsExplicitSerialAndNeverPersistsGridOrReplaysErrors() = runTest {
        val f = SizingFixture(this, split = true)
        f.controller.setPaneEditMode(PaneEditMode.RESIZE)
        assertEquals(PaneEditMode.NONE, f.controller.paneEditMode.value)
        f.controller.start()
        runCurrent()
        val frame = f.controller.frame.value!!
        f.controller.resizeDivider(frame, 0u, 1)
        assertTrue(f.connection.dividerRequests.isEmpty())
        f.controller.setPaneEditMode(PaneEditMode.RESIZE)
        assertEquals(PaneEditMode.RESIZE, f.controller.paneEditMode.value)
        f.controller.stepText(true)
        f.engines.first().keyboard("blocked".encodeToByteArray())
        assertEquals(PasteRequestResult.NOT_LIVE, f.controller.paste("blocked"))
        assertEquals(
            PasteRequestResult.NOT_LIVE,
            f.controller.pasteFromClipboard { error("must not read") },
        )
        f.controller.pressExtraKey(ExtraKey.ESCAPE)
        f.controller.toggleModifier(TerminalModifier.CTRL, lock = false)
        f.controller.toggleModifier(TerminalModifier.ALT, lock = true)
        assertEquals(ModifierLatch(), f.controller.engine.modifierLatch.value)
        f.controller.resizeDivider(frame, 0u, 0)
        f.controller.resizeDivider(frame.copy(layoutToken = "stale"), 0u, 1)
        f.controller.resizeDivider(frame, 99u, 1)
        assertTrue(f.connection.dividerRequests.isEmpty())
        val gate = CompletableDeferred<Unit>()
        f.connection.dividerGate = gate
        f.connection.onDividerResize = {
            val old = f.connection.snapshots.single()
            f.connection.snapshots.clear()
            f.connection.snapshots.add(
                old.copy(
                    windows =
                        old.windows.map { w ->
                            w.copy(
                                layoutToken = "server-clamped",
                                panes =
                                    w.panes.map { p ->
                                        if (p.id == 7uL) p.copy(width = 41u)
                                        else p.copy(x = 42u, width = 38u)
                                    },
                            )
                        },
                ),
            )
        }
        f.controller.resizeDivider(frame, 0u, 3)
        runCurrent()
        assertTrue(f.controller.paneEditUpdate.value.pending)
        assertEquals(39u.toUShort(), f.controller.frame.value!!.panes.first().snapshot.width)
        f.controller.setPaneEditMode(
            PaneEditMode.RESIZE,
        ) // pending operation cannot admit another edit
        f.controller.resizeDivider(frame, 0u, 1)
        runCurrent()
        assertEquals(listOf(Triple(2uL, 0u, 3)), f.connection.dividerRequests)
        assertEquals(listOf("split"), f.connection.dividerTokens)
        assertTrue(f.connection.inputs.isEmpty())
        assertEquals(1, f.connection.windowSizes.size)
        gate.complete(Unit)
        runCurrent()
        assertEquals(GridUpdateState(), f.controller.paneEditUpdate.value)
        assertEquals(TerminalGrid(80, 24), f.controller.frame.value!!.grid)
        assertEquals(
            "Server geometry, not the requested +3 preview",
            41u.toUShort(),
            f.controller.frame.value!!.panes.first().snapshot.width,
        )
        assertEquals(PaneEditMode.RESIZE, f.controller.paneEditMode.value)
        f.connection.dividerFailure = IllegalStateException("server error")
        f.controller.resizeDivider(f.controller.frame.value!!, 0u, -1)
        runCurrent()
        assertEquals("server error", f.controller.paneEditUpdate.value.error)
        advanceTimeBy(3000)
        runCurrent()
        assertEquals(2, f.connection.dividerRequests.size)
        assertEquals(listOf(TerminalGrid(80, 24)), f.persisted)
        f.controller.setPaneEditMode(PaneEditMode.NONE)
        f.engines.first().keyboard("restored".encodeToByteArray())
        runCurrent()
        assertEquals(1, f.connection.inputs.size)
        f.close()
    }

    @Test
    fun dividerCancellationBeforeDispatchAndGenerationChangesDiscardWork() = runTest {
        val f = SizingFixture(this, split = true)
        f.controller.start()
        runCurrent()
        f.controller.setPaneEditMode(PaneEditMode.RESIZE)
        f.controller.resizeDivider(f.controller.frame.value!!, 0u, 1)
        f.controller.setPaneEditMode(PaneEditMode.NONE)
        runCurrent()
        assertTrue(f.connection.dividerRequests.isEmpty())
        assertFalse(f.controller.paneEditUpdate.value.pending)
        f.controller.applySavedGridIntent(TerminalGrid(90, 30))
        f.controller.setPaneEditMode(PaneEditMode.RESIZE)
        assertEquals(PaneEditMode.NONE, f.controller.paneEditMode.value)
        advanceTimeBy(500)
        runCurrent()
        f.controller.setPaneEditMode(PaneEditMode.RESIZE)
        val gate = CompletableDeferred<Unit>()
        f.connection.dividerGate = gate
        f.controller.resizeDivider(f.controller.frame.value!!, 0u, 1)
        runCurrent()
        f.controller.closeRoute()
        runCurrent()
        assertEquals(PaneEditMode.NONE, f.controller.paneEditMode.value)
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, f.connection.dividerRequests.size)
        f.close()
    }

    @Test
    fun dividerModeRequiresAnAvailableDivider() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        f.controller.setPaneEditMode(PaneEditMode.RESIZE)
        assertEquals(PaneEditMode.NONE, f.controller.paneEditMode.value)
        f.close()
    }

    @Test
    fun siblingLayoutAdvancesSequenceWithoutReseedingButOwnAndUnknownChangesStayAuthoritative() =
        runTest {
            val f = SizingFixture(this, split = true)
            f.controller.start()
            runCurrent()
            val listener = f.service.listeners.single()
            val calls = f.connection.snapshotCalls
            val frame = f.controller.frame.value!!
            listener.onStructure(
                6u,
                StructureEvent(StructureKind.LAYOUT_CHANGE, null, 3u, null, null, "sibling layout"),
            )
            listener.onPaneDelta(7u, 7u, "after sibling".encodeToByteArray())
            runCurrent()
            assertEquals(calls, f.connection.snapshotCalls)
            assertSame(frame, f.controller.frame.value)
            assertEquals(listOf(1, 1), f.engines.map { it.replaced.size })
            assertEquals(listOf("after sibling"), f.engines[0].writes.map { it.decodeToString() })
            assertEquals(TerminalBinding(2u, 7u), f.controller.binding.value)
            assertEquals(1, f.connection.windowSizes.size)
            fun baseline(sequence: ULong, seed: String) {
                val screen = f.connection.snapshots.single()
                f.connection.snapshots.clear()
                f.connection.snapshots.add(
                    screen.copy(
                        watermark = sequence,
                        windows =
                            screen.windows.map { window ->
                                window.copy(
                                    width = 100u,
                                    height = 30u,
                                    panes =
                                        window.panes.map { pane ->
                                            pane.copy(
                                                x = if (pane.id == 7uL) 0u else 50u,
                                                width = if (pane.id == 7uL) 49u else 50u,
                                                height = 30u,
                                                seedRows = listOf(seed.encodeToByteArray()),
                                            )
                                        },
                                )
                            },
                    ),
                )
            }
            baseline(8u, "own layout")
            listener.onStructure(
                8u,
                StructureEvent(StructureKind.LAYOUT_CHANGE, null, 2u, null, null, "own layout"),
            )
            runCurrent()
            assertEquals(calls + 1, f.connection.snapshotCalls)
            assertEquals(TerminalGrid(100, 30), f.controller.frame.value!!.grid)
            baseline(9u, "same-size resync")
            listener.onResyncRequired()
            runCurrent()
            assertEquals(calls + 2, f.connection.snapshotCalls)
            baseline(10u, "unknown window")
            listener.onStructure(
                10u,
                StructureEvent(
                    StructureKind.LAYOUT_CHANGE,
                    null,
                    null,
                    null,
                    null,
                    "unknown layout",
                ),
            )
            runCurrent()
            baseline(11u, "renamed")
            listener.onStructure(
                11u,
                StructureEvent(StructureKind.WINDOW_RENAMED, null, 2u, null, "renamed", "rename"),
            )
            runCurrent()
            assertEquals(calls + 3, f.connection.snapshotCalls)
            assertEquals(listOf(4, 4), f.engines.map { it.replaced.size })
            assertEquals(
                listOf("unknown window", "unknown window"),
                f.engines.map { it.replaced.last().seedRows.single().decodeToString() },
            )
            assertEquals("renamed", f.controller.windows.value.single().name)
            assertEquals(1, f.connection.windowSizes.size)
            f.close()
        }

    @Test
    fun otherWindowsEventsAdvanceSequenceWithoutReseedingButOwnPanesAndNewWindowsDo() = runTest {
        val f = SizingFixture(this, split = true)
        val screen = f.connection.snapshots.single()
        val own = screen.windows.single()
        f.connection.snapshots.clear()
        f.connection.snapshots.add(
            screen.copy(
                windows =
                    listOf(
                        own,
                        own.copy(
                            id = 3u,
                            name = "sibling",
                            panes = own.panes.map { it.copy(id = it.id + 100uL) },
                        ),
                    ),
            ),
        )
        f.controller.start()
        runCurrent()
        val listener = f.service.listeners.single()
        val calls = f.connection.snapshotCalls
        val frame = f.controller.frame.value!!
        assertEquals(listOf(2uL, 3uL), f.controller.windows.value.map { it.id })
        // Another client switching windows, flow control that pauses a sibling's pane and then
        // continues it, and a sibling window closing.
        listener.onStructure(
            6u,
            StructureEvent(
                StructureKind.SESSION_WINDOW_CHANGED,
                1u,
                3u,
                null,
                null,
                "current window",
            ),
        )
        listener.onStructure(
            7u,
            StructureEvent(StructureKind.PANE_PAUSED, null, null, 107u, null, "sibling paused"),
        )
        listener.onStructure(
            8u,
            StructureEvent(
                StructureKind.PANE_CONTINUED,
                null,
                null,
                107u,
                null,
                "sibling continued",
            ),
        )
        listener.onStructure(
            9u,
            StructureEvent(StructureKind.WINDOW_CLOSE, null, 3u, null, null, "sibling closed"),
        )
        listener.onPaneDelta(7u, 10u, "after siblings".encodeToByteArray())
        runCurrent()
        assertEquals(
            "Nothing about other windows reseeds this lease",
            calls,
            f.connection.snapshotCalls,
        )
        assertSame(frame, f.controller.frame.value)
        assertEquals(listOf("after siblings"), f.engines[0].writes.map { it.decodeToString() })
        assertEquals(
            "A closed sibling leaves the window list",
            listOf(2uL),
            f.controller.windows.value.map { it.id },
        )
        // This window's own pane continuing still reseeds (a fresh capture), and so do a
        // new window and a pause naming no pane.
        for ((index, event) in
            listOf(
                    StructureEvent(
                        StructureKind.PANE_CONTINUED,
                        null,
                        null,
                        7u,
                        null,
                        "own continued",
                    ),
                    StructureEvent(StructureKind.WINDOW_ADD, null, 4u, null, null, "new window"),
                    StructureEvent(
                        StructureKind.PANE_PAUSED,
                        null,
                        null,
                        null,
                        null,
                        "pane-less pause",
                    ),
                )
                .withIndex()) {
            val sequence = (11 + index).toULong()
            f.connection.snapshots.clear()
            f.connection.snapshots.add(screen.copy(watermark = sequence))
            listener.onStructure(sequence, event)
            runCurrent()
            assertEquals(event.summary, calls + index + 1, f.connection.snapshotCalls)
        }
        f.close()
    }

    @Test
    fun aWindowLeaseAcceptsSkippedSequencesItsPreviousAccountsForAndReseedsOnAMissingOne() =
        runTest {
            val f = SizingFixture(this, split = true)
            f.controller.start()
            runCurrent()
            val listener = f.service.listeners.single()
            val calls = f.connection.snapshotCalls
            val screen = f.connection.snapshots.single()
            val watermark = screen.watermark
            // Other windows' output (watermark + 1, + 2) never reaches this lease.
            listener.onPaneDelta(
                7u,
                watermark + 3u,
                "after skip".encodeToByteArray(),
                previousSequence = watermark,
            )
            listener.onStructure(
                watermark + 5u,
                StructureEvent(StructureKind.LAYOUT_CHANGE, null, 3u, null, null, "sibling layout"),
                previousSequence = watermark + 3u,
            )
            listener.onPaneTitle(watermark + 6u, 7u, "title", previousSequence = watermark + 5u)
            listener.onPaneDelta(
                7u,
                watermark + 8u,
                " more".encodeToByteArray(),
                previousSequence = watermark + 6u,
            )
            runCurrent()
            assertEquals(calls, f.connection.snapshotCalls)
            assertEquals(
                listOf("after skip", " more"),
                f.engines[0].writes.map { it.decodeToString() },
            )
            assertEquals("title", f.controller.paneTitles.value[7uL])
            // An event whose predecessor this lease never received is a gap: one reseed.
            f.connection.snapshots.clear()
            f.connection.snapshots.add(screen.copy(watermark = watermark + 11u))
            listener.onPaneDelta(
                7u,
                watermark + 11u,
                "missing".encodeToByteArray(),
                previousSequence = watermark + 10u,
            )
            runCurrent()
            assertEquals(calls + 1, f.connection.snapshotCalls)
            assertEquals(
                listOf("after skip", " more"),
                f.engines[0].writes.map { it.decodeToString() },
            )
            // After a snapshot this lease's last delivery is usually older than its watermark.
            listener.onPaneDelta(
                7u,
                watermark + 13u,
                "after reseed".encodeToByteArray(),
                previousSequence = watermark + 8u,
            )
            runCurrent()
            assertEquals(calls + 1, f.connection.snapshotCalls)
            assertEquals("after reseed", f.engines[0].writes.last().decodeToString())
            // Deltas merged while a reseed is pending straddle its watermark: only the newer part
            // applies.
            f.connection.snapshots.clear()
            f.connection.snapshots.add(screen.copy(watermark = watermark + 15u))
            listener.onResyncRequired()
            listener.onPaneDelta(
                7u,
                watermark + 14u,
                "a".encodeToByteArray(),
                previousSequence = watermark + 13u,
            )
            listener.onPaneDelta(
                7u,
                watermark + 15u,
                "b".encodeToByteArray(),
                previousSequence = watermark + 14u,
            )
            listener.onPaneDelta(
                7u,
                watermark + 16u,
                "c".encodeToByteArray(),
                previousSequence = watermark + 15u,
            )
            runCurrent()
            assertEquals(calls + 2, f.connection.snapshotCalls)
            assertEquals(
                listOf("after reseed", "c"),
                f.engines[0].writes.takeLast(2).map { it.decodeToString() },
            )
            f.close()
        }

    @Test
    fun aResizeReseedsOnceWhicheverOfTheLayoutEventAndTheSizeReplyComesFirst() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        val listener = f.service.listeners.single()
        val screen = f.connection.snapshots.single()
        fun resized(watermark: ULong, grid: TerminalGrid) {
            f.connection.snapshots.clear()
            f.connection.snapshots.add(
                screen.copy(
                    watermark = watermark,
                    windows =
                        screen.windows.map { window ->
                            window.copy(
                                width = grid.columns.toUShort(),
                                height = grid.rows.toUShort(),
                                panes =
                                    window.panes.map {
                                        it.copy(
                                            width = grid.columns.toUShort(),
                                            height = grid.rows.toUShort(),
                                        )
                                    },
                            )
                        },
                ),
            )
        }
        // tmux's layout change lands first: it reseeds, and the size request then skips its own.
        var calls = f.connection.snapshotCalls
        f.connection.sizeGate = CompletableDeferred()
        f.controller.applySavedGridIntent(TerminalGrid(100, 30))
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(
            TerminalGrid(100, 30).columns,
            f.connection.windowSizes.last().second!!.columns.toInt(),
        )
        resized(6u, TerminalGrid(100, 30))
        listener.onStructure(
            6u,
            StructureEvent(StructureKind.LAYOUT_CHANGE, null, 2u, null, null, "own layout"),
        )
        runCurrent()
        assertEquals(calls + 1, f.connection.snapshotCalls)
        f.connection.sizeGate!!.complete(Unit)
        advanceTimeBy(1000)
        runCurrent()
        assertEquals("One reseed for the resize", calls + 1, f.connection.snapshotCalls)
        assertEquals(TerminalGrid(100, 30), f.controller.frame.value!!.grid)
        // The size reply lands first: its reseed already holds the layout event, which is then
        // skipped.
        calls = f.connection.snapshotCalls
        f.connection.sizeGate = null
        resized(7u, TerminalGrid(120, 40))
        f.controller.applySavedGridIntent(TerminalGrid(120, 40))
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(calls + 1, f.connection.snapshotCalls)
        listener.onStructure(
            7u,
            StructureEvent(StructureKind.LAYOUT_CHANGE, null, 2u, null, null, "own layout"),
        )
        runCurrent()
        assertEquals("Still one reseed for the resize", calls + 1, f.connection.snapshotCalls)
        assertEquals(TerminalGrid(120, 40), f.controller.frame.value!!.grid)
        // A snapshot installed meanwhile at another grid (a resync before tmux applied
        // the size) does not stand in for the size request's own reseed.
        calls = f.connection.snapshotCalls
        f.connection.sizeGate = CompletableDeferred()
        f.controller.applySavedGridIntent(TerminalGrid(90, 20))
        advanceTimeBy(1000)
        runCurrent()
        resized(8u, TerminalGrid(120, 40))
        listener.onResyncRequired()
        runCurrent()
        assertEquals(calls + 1, f.connection.snapshotCalls)
        resized(9u, TerminalGrid(90, 20))
        f.connection.sizeGate!!.complete(Unit)
        advanceTimeBy(1000)
        runCurrent()
        assertEquals("The size request still reseeds", calls + 2, f.connection.snapshotCalls)
        assertEquals(TerminalGrid(90, 20), f.controller.frame.value!!.grid)
        f.close()
    }

    @Test
    fun queuedGridEditSurvivesLayoutRefreshBeyondDebounce() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        f.controller.applySavedGridIntent(TerminalGrid(100, 30))
        val gate = CompletableDeferred<Unit>()
        f.connection.snapshotGate = gate
        f.service.listeners.single().onResyncRequired()
        runCurrent()
        advanceTimeBy(750)
        runCurrent()
        assertEquals(1, f.connection.windowSizes.size)
        assertTrue(f.controller.gridUpdate.value.pending)
        gate.complete(Unit)
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(WindowGrid(100u, 30u), f.connection.windowSizes.last().second)
        assertEquals(2, f.connection.windowSizes.size)
        assertEquals(TerminalGrid(100, 30), f.controller.frame.value!!.grid)
        assertEquals(GridUpdateState(), f.controller.gridUpdate.value)
        f.close()
    }

    @Test
    fun removingSecondaryPaneReleasesOnlyItsEngineAndRejectsLateCallbacks() = runTest {
        val f = SizingFixture(this, split = true)
        f.controller.start()
        runCurrent()
        f.controller.focusPane(8u)
        runCurrent()
        val screen = f.connection.snapshots.single()
        f.connection.snapshots.clear()
        f.connection.snapshots.add(
            screen.copy(
                windows =
                    screen.windows.map { window ->
                        window.copy(panes = window.panes.filter { it.id == 7uL })
                    },
            ),
        )
        f.service.listeners.single().onResyncRequired()
        runCurrent()
        assertEquals(7uL, f.controller.binding.value!!.paneId)
        assertEquals(listOf(7uL), f.controller.frame.value!!.panes.map { it.snapshot.id })
        assertEquals(listOf(0, 1), f.engines.map { it.closeCalls })
        f.engines[1].keyboard("retired".encodeToByteArray())
        f.service.listeners.single().onPaneDelta(8u, 6u, "late".encodeToByteArray())
        f.engines[0].keyboard("survivor".encodeToByteArray())
        runCurrent()
        assertEquals(listOf(7uL), f.connection.inputs.map { it.first })
        assertArrayEquals("survivor".encodeToByteArray(), f.connection.inputs.single().second)
        assertTrue(f.engines[1].writes.isEmpty())
        f.close()
        assertEquals(listOf(1, 1), f.engines.map { it.closeCalls })
    }

    @Test
    fun emptyWindowCatalogCannotAcquireAPinOrPublishLive() = runTest {
        val f = SizingFixture(this)
        val screen = f.connection.snapshots.single()
        f.connection.snapshots.clear()
        f.connection.snapshots.add(screen.copy(windows = emptyList()))
        f.controller.start()
        runCurrent()
        assertTrue(f.controller.state.value is TerminalUiState.Failed)
        assertNull(f.controller.frame.value)
        assertTrue(f.persisted.isEmpty())
        assertTrue(f.connection.windowSizes.isEmpty())
        f.close()
    }

    @Test
    fun initialGridAndFocusedPaneWaitForSuspendedDurableAcknowledgements() = runTest {
        val f = SizingFixture(this, split = true)
        val gridGate = CompletableDeferred<Unit>()
        f.persistGate = gridGate
        f.controller.start()
        runCurrent()
        assertTrue(f.connection.windowSizes.isEmpty())
        assertNull(f.controller.frame.value)
        assertTrue(f.controller.state.value is TerminalUiState.Attaching)
        f.engines.single().keyboard("must not enter SSH before Live".encodeToByteArray())
        runCurrent()
        assertTrue(f.connection.inputs.isEmpty())
        gridGate.complete(Unit)
        runCurrent()
        assertTrue(f.controller.state.value is TerminalUiState.Live)
        val focusGate = CompletableDeferred<Unit>()
        f.bindingGate = focusGate
        f.controller.focusPane(8u)
        runCurrent()
        assertEquals(7uL, f.controller.binding.value!!.paneId)
        focusGate.complete(Unit)
        runCurrent()
        assertEquals(8uL, f.controller.binding.value!!.paneId)
        f.engines.last().keyboard("right only".encodeToByteArray())
        runCurrent()
        assertEquals(listOf(8uL), f.connection.inputs.map { it.first })
        f.close()
    }

    @Test
    fun sizingAndFocusActionsBeforeLiveCannotCreateWork() = runTest {
        val f = SizingFixture(this)
        f.controller.stepText(true)
        f.controller.focusPane(8u)
        f.controller.retryGrid()
        assertTrue(f.connection.windowSizes.isEmpty())
        f.close()
        // A pending grid edit blocks pane editing until it settles.
        val pending = SizingFixture(this, split = true)
        pending.controller.start()
        runCurrent()
        pending.controller.applySavedGridIntent(TerminalGrid(100, 30))
        assertTrue(pending.controller.gridUpdate.value.pending)
        pending.controller.setPaneEditMode(PaneEditMode.REARRANGE)
        assertEquals(PaneEditMode.NONE, pending.controller.paneEditMode.value)
        pending.close()
    }

    @Test
    fun textStepDuringCanonicalReconciliationCannotStartFromRetiringRenderer() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        f.connection.snapshotGate = gate
        f.service.listeners.single().onResyncRequired()
        runCurrent()
        f.controller.stepText(true)
        gate.complete(Unit)
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(1, f.connection.windowSizes.size)
        f.controller.stepText(true)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(WindowGrid(73u, 22u), f.connection.windowSizes.last().second)
        f.close()
    }

    @Test
    fun cumulativePinchHasExpectedDirectionBoundsAndNoFeedbackDrift() {
        val grid = TerminalGrid(80, 24)
        assertEquals(TerminalGrid(40, 12), grid.pinched(2f))
        assertEquals(TerminalGrid(160, 48), grid.pinched(.5f))
        assertEquals(TerminalGrid(2, 2), grid.pinched(1000f))
        assertEquals(TerminalGrid(512, 256), grid.pinched(.001f))
        assertEquals(TerminalGrid(512, 256), TerminalGrid(900, 800).pinched(1f))
        assertEquals(WindowGrid(80u, 24u), grid.toCore())
        for (scale in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) { grid.pinched(scale) }
        }
        for ((cols, rows) in listOf(1 to 24, 80 to 1, 65536 to 24, 80 to 65536)) {
            assertThrows(IllegalArgumentException::class.java) { TerminalGrid(cols, rows) }
        }
    }

    @Test
    fun textStepsChangeAtLeastACellEachWayWithinTmuxLimits() {
        // About a tenth bigger or smaller text in the same bounds, back again exactly.
        assertEquals(TerminalGrid(73, 22), TerminalGrid(80, 24).stepped(bigger = true))
        assertEquals(TerminalGrid(80, 24), TerminalGrid(73, 22).stepped(bigger = false))
        assertEquals(TerminalGrid(88, 26), TerminalGrid(80, 24).stepped(bigger = false))
        // A small grid still moves a cell each way, within tmux's limits; at them there is no step.
        assertEquals(TerminalGrid(4, 2), TerminalGrid(5, 3).stepped(bigger = true))
        assertEquals(TerminalGrid(6, 4), TerminalGrid(5, 3).stepped(bigger = false))
        assertNull(TerminalGrid(2, 2).stepped(bigger = true))
        assertEquals(TerminalGrid(512, 256), TerminalGrid(500, 250).stepped(bigger = false))
        assertNull(TerminalGrid(512, 256).stepped(bigger = false))
        // From a grid beyond them (tmux's own, adopted on attach) Bigger comes within them;
        // Smaller, which the limits would
        // turn into fewer cells, does nothing.
        assertEquals(TerminalGrid(512, 256), TerminalGrid(900, 800).stepped(bigger = true))
        assertNull(TerminalGrid(900, 800).stepped(bigger = false))
        assertNull(TerminalGrid(40, 300).stepped(bigger = false))
    }

    @Test
    fun viewportFitIsUniformAndIncludesIntegralRowPitchWithoutClippingFloor() {
        val grid = TerminalGrid(80, 24)
        fun fit(width: Int, height: Int) =
            fitGridFont(grid, width, height) { size -> size * .5f to kotlin.math.ceil(size) }
        assertEquals(10f, fit(400, 240), .002f)
        assertEquals(5f, fit(200, 120), .002f)
        assertEquals(2f, fit(80, 1000), .002f)
        assertEquals(1f, fit(1000, 24), .002f)
        assertEquals(.01f, fit(0, 0), .001f)
        val pane = snapshot().windows.single()
        assertEquals(grid, pane.grid())
        assertEquals(TerminalGrid(90, 30), pane.copy(width = 90u, height = 30u).grid())
        val split =
            listOf(
                pane.panes.single().copy(width = 39u),
                pane.panes.single().copy(id = 8u, x = 40u, width = 40u, height = 12u),
            )
        for (ordered in listOf(split, split.reversed())) {
            assertEquals(grid, pane.copy(width = 0u, height = 0u, panes = ordered).grid())
        }
    }

    @Test
    fun legacyCollectionRoundTripKeepsAbsentGridAndNewIntentWithoutTerminalContents() {
        val old =
            twoTileCollection().copy(tiles = twoTileCollection().tiles.map { it.copy(grid = null) })
        val bytes = CollectionCodec.encode(old)
        assertFalse(bytes.decodeToString().contains("grid"))
        assertEquals(old, CollectionDocument.decode(bytes).layout)
        val updated = old.copy(tiles = old.tiles.map { it.copy(grid = TerminalGrid(120, 40)) })
        assertEquals(updated, CollectionDocument.decode(CollectionCodec.encode(updated)).layout)
    }

    @Test
    fun fractionalFontFitChangesAtEveryViewportPixelInBothDirections() {
        val grid = TerminalGrid(80, 24)
        fun fit(width: Int, height: Int) =
            fitGridFont(grid, width, height) { size -> size * .6f to size * 1.2f }
        for (heightLimited in listOf(true, false)) {
            val sizes =
                (240..263).map { extent ->
                    val fitted = if (heightLimited) fit(2000, extent) else fit(extent, 2000)
                    val expected = extent / if (heightLimited) 28.8f else 48f
                    assertEquals(expected, fitted, .002f)
                    fitted
                }
            assertTrue(
                "Every one-pixel increase must change the font",
                sizes.zipWithNext().all { (a, b) -> b > a },
            )
            assertTrue(
                "Zooming out follows the same continuous sizing",
                sizes.reversed().zipWithNext().all { (a, b) -> b < a },
            )
            assertEquals(sizes.first(), if (heightLimited) fit(2000, 240) else fit(240, 2000), 0f)
        }
    }

    @Test
    fun attachPersistsBeforePinAndRendersEveryPaneWithoutClientResize() = runTest {
        val f = SizingFixture(this, split = true)
        f.controller.start()
        runCurrent()
        assertEquals(listOf(TerminalGrid(80, 24)), f.persisted)
        assertEquals(listOf(Triple(2uL, WindowGrid(80u, 24u), true)), f.connection.windowSizes)
        assertEquals(2, f.controller.frame.value!!.panes.size)
        assertEquals(listOf(7uL, 8uL), f.engines.map { it.replaced.single().id })
        assertTrue(f.controller.state.value is TerminalUiState.Live)
        assertEquals(1, f.connection.snapshotCalls)
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(1, f.connection.windowSizes.size)
        f.close()
        assertEquals(null, f.connection.windowSizes.last().second)
        assertEquals(listOf(1, 1), f.engines.map { it.closeCalls })
    }

    @Test
    fun aHiddenOrBackgroundedTileGivesItsWindowSizeBackUntilItShows() = runTest {
        // Other tmux clients size the window while TNTmux doesn't show it.
        val f = SizingFixture(this)
        val shown = Any()
        f.controller.showPresentation(shown)
        f.controller.start()
        runCurrent()
        assertEquals(listOf(Triple(2uL, WindowGrid(80u, 24u), true)), f.connection.windowSizes)
        // Off screen through the grace while foregrounded: output pauses, while the size pin stays
        // held to avoid resize churn across panning.
        f.controller.hidePresentation(shown)
        runCurrent()
        advanceTimeBy(OutputVisibility.HIDDEN_GRACE_MILLIS - 1)
        runCurrent()
        assertEquals(1, f.connection.windowSizes.size)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, f.connection.windowSizes.size)
        assertEquals(listOf<ULong?>(2u, null), f.connection.outputWindows)
        // Backgrounding releases the retained pin so other tmux clients can size the window.
        f.controller.setPresentationForeground(false)
        runCurrent()
        assertEquals(Triple(2uL, null, false), f.connection.windowSizes.last())
        // A grid edit meanwhile is saved, and sends nothing.
        f.controller.applySavedGridIntent(TerminalGrid(100, 30))
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(TerminalGrid(100, 30), f.persisted.last())
        assertEquals(2, f.connection.windowSizes.size)
        assertFalse(f.controller.gridUpdate.value.pending)
        // Another client resized it; returning to foreground and showing pins the tile's own grid
        // again before its output resumes.
        val now = f.connection.snapshots.last()
        f.connection.snapshots.clear()
        f.connection.snapshots.add(
            now.copy(
                windows =
                    now.windows.map { window ->
                        window.copy(
                            width = 120u,
                            height = 40u,
                            panes = window.panes.map { it.copy(width = 120u, height = 40u) },
                        )
                    },
            ),
        )
        f.controller.setPresentationForeground(true)
        f.controller.showPresentation(shown)
        runCurrent()
        assertEquals(Triple(2uL, WindowGrid(100u, 30u), true), f.connection.windowSizes.last())
        assertEquals(TerminalGrid(100, 30), f.controller.frame.value!!.grid)
        assertFalse(f.controller.outputSuspended.value)
        assertTrue(f.controller.state.value is TerminalUiState.Live)
        // The background gives it back at once, and the foreground pins it again.
        f.controller.setPresentationForeground(false)
        runCurrent()
        assertEquals(Triple(2uL, null, false), f.connection.windowSizes.last())
        f.controller.setPresentationForeground(true)
        runCurrent()
        assertEquals(Triple(2uL, WindowGrid(100u, 30u), true), f.connection.windowSizes.last())
        // A release tmux never confirms is only logged: the next pin takes the window either way.
        f.connection.sizeFailure =
            TntmuxException.Timeout(TimeoutOperation.RELEASE_SIZING_DEADLINE, RetryClass.TRANSIENT)
        f.controller.setPresentationForeground(false)
        runCurrent()
        assertEquals(6, f.connection.windowSizes.size)
        assertTrue(f.controller.state.value is TerminalUiState.Live)
        f.connection.sizeFailure = null
        f.controller.setPresentationForeground(true)
        runCurrent()
        assertEquals(Triple(2uL, WindowGrid(100u, 30u), true), f.connection.windowSizes.last())
        // A resize still in flight as the tile hides: the release waits for it (the core refuses a
        // second window request).
        f.connection.sizeGate = CompletableDeferred()
        f.controller.applySavedGridIntent(TerminalGrid(90, 28))
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(Triple(2uL, WindowGrid(90u, 28u), false), f.connection.windowSizes.last())
        f.controller.setPresentationForeground(false)
        runCurrent()
        assertEquals(8, f.connection.windowSizes.size)
        f.connection.sizeGate!!.complete(Unit)
        runCurrent()
        assertEquals(Triple(2uL, null, false), f.connection.windowSizes.last())
        // Hidden while its pin is in flight, then shown during the release that follows: it pins
        // again at once, rather
        // than staying without output until visibility next changes.
        val pin = CompletableDeferred<Unit>()
        f.connection.sizeGate = pin
        f.controller.setPresentationForeground(true)
        runCurrent()
        assertEquals(Triple(2uL, WindowGrid(90u, 28u), true), f.connection.windowSizes.last())
        f.controller.setPresentationForeground(false)
        runCurrent()
        val release = CompletableDeferred<Unit>()
        f.connection.sizeGate = release
        pin.complete(Unit)
        runCurrent()
        assertEquals(Triple(2uL, null, false), f.connection.windowSizes.last())
        f.controller.setPresentationForeground(true)
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertEquals(Triple(2uL, WindowGrid(90u, 28u), true), f.connection.windowSizes.last())
        assertFalse(f.controller.outputSuspended.value)
        assertTrue(f.controller.state.value is TerminalUiState.Live)
        f.connection.sizeGate = null
        f.close()
        assertEquals(Triple(2uL, null, false), f.connection.windowSizes.last())
        assertEquals(13, f.connection.windowSizes.size)
    }

    @Test
    fun aRevealsPinWaitsUpToTenSecondsForAReleaseTheCoreStillHolds() = runTest {
        // A release the core didn't confirm within its two seconds stays pending there until tmux
        // answers it, and the core
        // refuses a pin meanwhile: the reveal's pin waits for that answer, retrying every 250 ms.
        val pending = TntmuxException.Busy(BusyReason.SIZING_PENDING, RetryClass.FATAL)
        fun refused(failure: Exception) =
            SizingFixture(this).also { f ->
                f.controller.showPresentation(Any())
                f.controller.start()
                runCurrent()
                f.controller.setPresentationForeground(false)
                runCurrent()
                f.connection.sizeFailure = failure
                f.controller.setPresentationForeground(true)
                runCurrent()
            }
        fun SizingFixture.pins() = connection.windowSizes.count { it.third }
        val f = refused(pending)
        assertEquals(Triple(2uL, WindowGrid(80u, 24u), true), f.connection.windowSizes.last())
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1 + 5, f.pins())
        assertTrue(f.controller.outputSuspended.value)
        f.connection.sizeFailure = null
        advanceTimeBy(250)
        runCurrent()
        assertEquals(1 + 6, f.pins())
        assertFalse(f.controller.outputSuspended.value)
        assertTrue(f.controller.state.value is TerminalUiState.Live)
        f.close()
        // Not for longer: then the refresh fails, as a refused pin's always has, and the workspace
        // reattaches. The tile keeps its frame, stale, meanwhile.
        val stuck = refused(pending)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1 + 41, stuck.pins())
        assertEquals(
            "Terminal refresh failed.",
            (stuck.controller.state.value as TerminalUiState.Reconnecting).errorMessage,
        )
        stuck.close()
        // Nor once the tile hides again: the reattach waits until it shows.
        val rehidden = refused(pending)
        advanceTimeBy(250)
        runCurrent()
        rehidden.controller.setPresentationForeground(false)
        advanceTimeBy(250)
        runCurrent()
        assertEquals(1 + 3, rehidden.pins())
        assertEquals(
            "Terminal refresh failed.",
            (rehidden.controller.state.value as TerminalUiState.Reconnecting).errorMessage,
        )
        rehidden.close()
        // Any other refusal fails it at once.
        val other =
            refused(
                TntmuxException.Rejected(RejectionReason.NOT_WINDOW_OWNER, RetryClass.FATAL, null),
            )
        assertEquals(1 + 1, other.pins())
        assertEquals(
            "Terminal refresh failed.",
            (other.controller.state.value as TerminalUiState.Reconnecting).errorMessage,
        )
        other.close()
    }

    @Test
    fun allPaneDeltasStayIsolatedAndOnlyFocusedPaneAcceptsKeyboardAndPaste() = runTest {
        val f = SizingFixture(this, split = true)
        f.controller.start()
        runCurrent()
        val listener = f.service.listeners.single()
        listener.onPaneDelta(7u, 6u, "left".encodeToByteArray())
        listener.onPaneDelta(8u, 7u, "right".encodeToByteArray())
        listener.onPaneDelta(99u, 8u, "sibling".encodeToByteArray())
        runCurrent()
        assertEquals(listOf("left"), f.engines[0].writes.map { it.decodeToString() })
        assertEquals(listOf("right"), f.engines[1].writes.map { it.decodeToString() })
        f.engines[1].keyboard("ignored".encodeToByteArray())
        runCurrent()
        assertTrue(f.connection.inputs.isEmpty())
        f.controller.focusPane(8u)
        runCurrent()
        assertEquals(8uL, (f.controller.state.value as TerminalUiState.Live).paneId)
        assertSame(f.engines[1], f.controller.engine)
        f.engines[0].keyboard("ignored too".encodeToByteArray())
        f.engines[1].keyboard("right input".encodeToByteArray())
        assertEquals(PasteRequestResult.QUEUED, f.controller.pasteFromClipboard { "literal" })
        runCurrent()
        assertEquals(listOf(8uL), f.connection.inputs.map { it.first })
        assertEquals(listOf(8uL), f.connection.pastes.map { it.paneId })
        f.controller.focusPane(99u)
        f.controller.focusPane(8u)
        runCurrent()
        assertEquals(8uL, f.controller.binding.value!!.paneId)
        f.close()
        f.engines.forEach { it.keyboard("revoked native callback".encodeToByteArray()) }
        runCurrent()
        assertEquals(
            "closed pane callbacks cannot leak into another owner",
            listOf(8uL),
            f.connection.inputs.map { it.first },
        )
    }

    @Test
    fun debouncePersistsOnlyLatestGridAndReconcilesBeforeSettling() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        // Two text steps, which only the tile saves: the second steps from the first, unsent.
        val latest = TerminalGrid(80, 24).stepped(bigger = false)!!.stepped(bigger = false)!!
        f.controller.stepText(false)
        advanceTimeBy(100)
        f.controller.stepText(false)
        advanceTimeBy(249)
        runCurrent()
        assertEquals(1, f.connection.windowSizes.size)
        advanceTimeBy(251)
        runCurrent()
        assertEquals(listOf(TerminalGrid(80, 24), latest), f.persisted)
        assertEquals(latest.toCore(), f.connection.windowSizes.last().second)
        assertEquals(latest, f.controller.frame.value!!.grid)
        assertEquals(GridUpdateState(), f.controller.gridUpdate.value)
        f.controller.applySavedGridIntent(latest)
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(2, f.connection.windowSizes.size)
        f.close()
    }

    @Test
    fun textStepsDuringAResizeInFlightStepFromItAndAreSentAfterIt() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        f.connection.sizeGate = gate
        f.controller.applySavedGridIntent(TerminalGrid(100, 30))
        advanceTimeBy(500)
        runCurrent()
        // Two steps while 100×30 is still on its way: each from the grid to be sent, not the one
        // shown.
        f.controller.stepText(true)
        f.controller.stepText(true)
        gate.complete(Unit)
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(
            listOf(80, 100, 83),
            f.connection.windowSizes.map { it.second!!.columns.toInt() },
        )
        assertEquals(TerminalGrid(83, 25), f.controller.frame.value!!.grid)
        assertEquals(TerminalGrid(83, 25), f.persisted.last())
        f.close()
        f.controller.stepText(true)
        f.controller.retryGrid()
    }

    @Test
    fun fullscreenPresentationIsSentButNeverSavedAndRestoreResendsTheSavedGrid() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        val saved = TerminalGrid(80, 24)
        assertEquals(listOf(saved), f.persisted)
        val pinned = f.connection.windowSizes.size
        f.controller.presentGrid(TerminalGrid(1000, 300))
        assertTrue(f.controller.gridUpdate.value.pending)
        f.controller.presentGrid(TerminalGrid(120, 40))
        f.controller.presentGrid(TerminalGrid(120, 40))
        advanceTimeBy(500)
        runCurrent()
        // Coalesced: only the newest fit is sent, and it is never saved.
        assertEquals(
            listOf(WindowGrid(120u, 40u)),
            f.connection.windowSizes.drop(pinned).map { it.second },
        )
        assertEquals(TerminalGrid(120, 40), f.controller.frame.value!!.grid)
        assertFalse(f.controller.gridUpdate.value.pending)
        assertEquals(listOf(saved), f.persisted)
        // A text step cannot edit the saved grid while presenting (fullscreen's steps are its own).
        f.controller.stepText(true)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(1, f.connection.windowSizes.size - pinned)
        // A failed send keeps the fit pending; Retry sends it again.
        f.connection.sizeFailure = IllegalStateException("tmux refused")
        f.controller.presentGrid(TerminalGrid(110, 35))
        advanceTimeBy(500)
        runCurrent()
        assertEquals("tmux refused", f.controller.gridUpdate.value.error)
        f.connection.sizeFailure = null
        // A layout refresh never retries it behind the user's back.
        val sends = f.connection.windowSizes.size
        f.service.listeners.single().onResyncRequired()
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(sends, f.connection.windowSizes.size)
        assertEquals("tmux refused", f.controller.gridUpdate.value.error)
        f.controller.retryGrid()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(TerminalGrid(110, 35), f.controller.frame.value!!.grid)
        assertEquals(GridUpdateState(), f.controller.gridUpdate.value)
        // Restore sends exactly the saved grid again; nothing new is saved.
        f.controller.presentGrid(null)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(WindowGrid(80u, 24u), f.connection.windowSizes.last().second)
        assertEquals(saved, f.controller.frame.value!!.grid)
        assertEquals(setOf(saved), f.persisted.toSet())
        f.close()
    }

    @Test
    fun presentationIsPinnedOnAttachReconnectAndLateLiveWhileSavedEditsWaitForRestore() = runTest {
        val f = SizingFixture(this)
        // Chosen before Live: the first pin is the fit, while the saved grid is committed as the
        // intent.
        f.controller.presentGrid(TerminalGrid(100, 30))
        f.controller.start()
        runCurrent()
        assertEquals(WindowGrid(100u, 30u), f.connection.windowSizes.single().second)
        assertEquals(listOf(TerminalGrid(80, 24)), f.persisted)
        assertEquals(GridUpdateState(), f.controller.gridUpdate.value)
        // A durable saved-grid edit while presenting keeps tmux at the fit until Restore sends it.
        f.controller.applySavedGridIntent(TerminalGrid(90, 20))
        advanceTimeBy(500)
        runCurrent()
        assertEquals(1, f.connection.windowSizes.size)
        assertEquals(listOf(TerminalGrid(80, 24)), f.persisted)
        // A fit chosen after the first pin but before Live is sent once Live arrives.
        val late = SizingFixture(this)
        val pin = CompletableDeferred<Unit>()
        late.connection.sizeGate = pin
        late.controller.start()
        runCurrent()
        late.controller.presentGrid(TerminalGrid(110, 35))
        assertFalse(late.controller.gridUpdate.value.pending)
        pin.complete(Unit)
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(
            listOf(WindowGrid(80u, 24u), WindowGrid(110u, 35u)),
            late.connection.windowSizes.map { it.second },
        )
        assertEquals(TerminalGrid(110, 35), late.controller.frame.value!!.grid)
        late.close()
        // A reconnect re-pins the fit, including one chosen while disconnected.
        f.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        runCurrent()
        f.controller.presentGrid(TerminalGrid(120, 40))
        f.controller.retry()
        runCurrent()
        val recovered = f.service.connections.last()
        assertEquals(WindowGrid(120u, 40u), recovered.windowSizes.first().second)
        f.controller.presentGrid(null)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(WindowGrid(90u, 20u), recovered.windowSizes.last().second)
        assertEquals(TerminalGrid(90, 20), f.persisted.last())
        f.close()
    }

    @Test
    fun fullscreenFitsWaitForPaneEditsSoTheyNeverTargetAResizedLayout() = runTest {
        val f = SizingFixture(this, split = true)
        f.controller.start()
        runCurrent()
        val sends = f.connection.windowSizes.size
        f.controller.setPaneEditMode(PaneEditMode.REARRANGE)
        f.controller.presentGrid(TerminalGrid(100, 30))
        advanceTimeBy(500)
        runCurrent()
        assertEquals(sends, f.connection.windowSizes.size)
        assertEquals(PaneEditMode.REARRANGE, f.controller.paneEditMode.value)
        f.controller.setPaneEditMode(PaneEditMode.NONE)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(WindowGrid(100u, 30u), f.connection.windowSizes.last().second)
        // Released while an edit is in flight: sent once that edit finishes.
        f.controller.setPaneEditMode(PaneEditMode.RESIZE)
        val gate = CompletableDeferred<Unit>()
        f.connection.dividerGate = gate
        f.controller.resizeDivider(f.controller.frame.value!!, 0u, 1)
        runCurrent()
        assertTrue(f.controller.paneEditUpdate.value.pending)
        f.controller.presentGrid(null)
        f.controller.setPaneEditMode(PaneEditMode.NONE)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(WindowGrid(100u, 30u), f.connection.windowSizes.last().second)
        gate.complete(Unit)
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(WindowGrid(80u, 24u), f.connection.windowSizes.last().second)
        f.close()
    }

    @Test
    fun aTextStepWhileDisconnectedDoesNothingAndResizingWorksAfterRecovery() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        f.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        runCurrent()
        val sent = f.connection.windowSizes.size
        f.controller.stepText(true)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(sent, f.connection.windowSizes.size)
        assertNotNull("The last frame stays visible while disconnected", f.controller.frame.value)
        f.controller.setPaneEditMode(PaneEditMode.RESIZE)
        assertEquals(
            "No pane editing without a live terminal",
            PaneEditMode.NONE,
            f.controller.paneEditMode.value,
        )
        f.controller.retry()
        runCurrent()
        val recovered = f.service.connections.last()
        f.controller.applySavedGridIntent(TerminalGrid(120, 40))
        advanceTimeBy(500)
        runCurrent()
        assertEquals(WindowGrid(120u, 40u), recovered.windowSizes.last().second)
        assertEquals(TerminalGrid(120, 40), f.controller.frame.value!!.grid)
        f.controller.applySavedGridIntent(TerminalGrid(900, 800))
        advanceTimeBy(500)
        runCurrent()
        assertEquals(WindowGrid(512u, 256u), recovered.windowSizes.last().second)
        f.close()
    }

    @Test
    fun rejectedRemoteResizeRetainsDurableIntentAndRequiresExplicitRetry() = runTest {
        for ((failure, message) in
            listOf(
                IllegalStateException("tmux rejected") to "tmux rejected",
                TntmuxException.Timeout(TimeoutOperation.REQUEST_DEADLINE, RetryClass.TRANSIENT) to
                    "tmux did not confirm the change. Refresh and check before trying again.",
            )) {
            val f = SizingFixture(this)
            f.controller.start()
            runCurrent()
            f.connection.sizeFailure = failure
            // A text step, which only the tile saves: saved before the send that fails.
            val stepped = TerminalGrid(80, 24).stepped(bigger = false)!!
            f.controller.stepText(false)
            advanceTimeBy(1000)
            runCurrent()
            assertEquals(stepped, f.persisted.last())
            assertTrue(f.controller.state.value is TerminalUiState.Live)
            assertEquals(message, f.controller.gridUpdate.value.error)
            assertEquals(2, f.connection.windowSizes.size)
            f.connection.sizeFailure = null
            f.controller.retryGrid()
            advanceTimeBy(500)
            runCurrent()
            assertEquals(stepped, f.controller.frame.value!!.grid)
            f.close()
        }
    }

    @Test
    fun resizeFailureWithoutMessageStillOffersExplicitRetry() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        f.connection.sizeFailure = Exception()
        f.controller.applySavedGridIntent(TerminalGrid(100, 30))
        advanceTimeBy(500)
        runCurrent()
        assertEquals(
            GridUpdateState(pending = true, error = "Sizing failed. Retry."),
            f.controller.gridUpdate.value,
        )
        f.connection.sizeFailure = null
        f.controller.retryGrid()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(TerminalGrid(100, 30), f.controller.frame.value!!.grid)
        f.close()
    }

    @Test
    fun oneInFlightResizeAppliesNewestPendingLastAndCloseInvalidatesCompletion() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        f.connection.sizeGate = gate
        f.controller.applySavedGridIntent(TerminalGrid(100, 30))
        advanceTimeBy(500)
        runCurrent()
        f.controller.applySavedGridIntent(TerminalGrid(120, 40))
        runCurrent()
        assertEquals(2, f.connection.windowSizes.size)
        gate.complete(Unit)
        runCurrent()
        assertEquals(
            listOf(80, 100, 120),
            f.connection.windowSizes.map { it.second!!.columns.toInt() },
        )
        assertEquals(TerminalGrid(120, 40), f.controller.frame.value!!.grid)
        val late = CompletableDeferred<Unit>()
        f.connection.sizeGate = late
        f.controller.applySavedGridIntent(TerminalGrid(140, 50))
        advanceTimeBy(500)
        runCurrent()
        f.controller.close()
        runCurrent()
        late.complete(Unit)
        runCurrent()
        assertTrue(f.controller.state.value is TerminalUiState.Closed)
        assertEquals(1, f.connection.detaches)
        assertEquals(1, f.engines.single().closeCalls)
    }

    @Test
    fun resizeReportsAClosedWindowWithoutRetryingTheSession() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        f.connection.sizeFailure = TntmuxException.WindowGone(RetryClass.NEEDS_USER)
        f.controller.applySavedGridIntent(TerminalGrid(100, 30))
        advanceTimeBy(500)
        runCurrent()
        assertEquals(TargetLoss.WINDOW, f.controller.state.value.lostTarget)
        assertEquals(false, f.recoveryResults.last())
        f.close()
    }

    @Test
    fun aRetryableSizingFailureAfterCloseRequestsNoRecovery() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        val late = CompletableDeferred<Unit>()
        f.connection.sizeGate = late
        f.controller.applySavedGridIntent(TerminalGrid(100, 30))
        advanceTimeBy(500)
        runCurrent()
        f.controller.close()
        runCurrent()
        f.connection.sizeFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        late.complete(Unit)
        runCurrent()
        // Only the attach's own report: the late failure reports nothing.
        assertEquals(listOf<Boolean?>(null), f.recoveryResults)
        assertTrue(f.controller.state.value is TerminalUiState.Closed)
        assertEquals(1, f.connection.detaches)
    }

    @Test
    fun aCancelledSizeRequestIsNoFailureAndCloseStillDisposes() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        f.connection.sizeGate = gate
        f.connection.sizeFailure = kotlinx.coroutines.CancellationException("size cancelled")
        f.controller.applySavedGridIntent(TerminalGrid(100, 30))
        advanceTimeBy(500)
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertTrue(f.controller.state.value !is TerminalUiState.Failed)
        f.close()
        assertTrue(f.controller.state.value is TerminalUiState.Closed)
        assertEquals(1, f.connection.detaches)
    }

    @Test
    fun ownerCancellationWithAGridQueuedStartsNoSizeRequest() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        val sent = f.connection.windowSizes.size
        f.controller.applySavedGridIntent(TerminalGrid(100, 30))
        runCurrent()
        // The owner goes before the request's debounce ends: no worker may start, or restart, after
        // it.
        backgroundScope.coroutineContext[kotlinx.coroutines.Job]!!.cancelChildren()
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(sent, f.connection.windowSizes.size)
    }

    @Test
    fun canceledDurableWriteCannotSendOrRecreateClosedTile() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        f.persistGate = CompletableDeferred()
        f.controller.stepText(true)
        advanceTimeBy(500)
        runCurrent()
        f.controller.close()
        runCurrent()
        f.persistGate!!.complete(Unit)
        runCurrent()
        assertEquals(2, f.connection.windowSizes.size) // initial pin + release only
        assertNull(f.connection.windowSizes.last().second)
        assertEquals(1, f.connection.detaches)
    }

    @Test
    fun initialPersistenceFailureNeverPinsAndLargeServerGridSurvivesUntilEdit() = runTest {
        val failed = SizingFixture(this)
        failed.persistFailure = IllegalStateException("disk full")
        failed.controller.start()
        runCurrent()
        assertTrue(failed.controller.state.value is TerminalUiState.Failed)
        assertTrue(failed.connection.windowSizes.isEmpty())
        failed.close()
        val large = SizingFixture(this, initial = TerminalGrid(900, 800))
        large.controller.start()
        runCurrent()
        assertEquals(WindowGrid(900u, 800u), large.connection.windowSizes.single().second)
        assertEquals(TerminalGrid(900, 800), large.controller.frame.value!!.grid)
        // Any grid edit, a text step's too, keeps within tmux's limits: Bigger text comes within
        // them, and Smaller, which
        // the limits would turn into fewer cells, does nothing.
        large.controller.stepText(false)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(1, large.connection.windowSizes.size)
        large.controller.stepText(true)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(WindowGrid(512u, 256u), large.connection.windowSizes.last().second)
        large.close()
    }

    @Test
    fun focusedPaneRemovalUsesTopLeftSurvivorAndClosesOnlyRemovedEngine() = runTest {
        val f = SizingFixture(this, split = true)
        f.controller.start()
        runCurrent()
        f.controller.focusPane(8u)
        runCurrent()
        val screen = f.connection.snapshots.single()
        f.connection.snapshots.clear()
        f.connection.snapshots.add(
            screen.copy(
                watermark = 6u,
                windows =
                    screen.windows.map { window ->
                        window.copy(panes = window.panes.filter { it.id == 7uL })
                    },
            ),
        )
        f.service.listeners.single().onResyncRequired()
        runCurrent()
        assertEquals(7uL, f.controller.binding.value!!.paneId)
        assertEquals(listOf(7uL), f.controller.frame.value!!.panes.map { it.snapshot.id })
        assertEquals(1, f.engines[1].closeCalls)
        assertEquals(0, f.engines[0].closeCalls)
        assertEquals(1, f.connection.windowSizes.size)
        f.close()
    }

    @Test
    fun focusPersistenceFailureKeepsOldInputOwnerAndAllowsTapRetry() = runTest {
        val f = SizingFixture(this, split = true)
        f.controller.start()
        runCurrent()
        f.bindingFailure = IllegalStateException("disk full")
        f.controller.focusPane(8u)
        runCurrent()
        assertEquals(7uL, f.controller.binding.value!!.paneId)
        assertNotNull(f.controller.focusError.value)
        f.bindingFailure = null
        f.controller.focusPane(8u)
        runCurrent()
        assertEquals(8uL, f.controller.binding.value!!.paneId)
        assertNull(f.controller.focusError.value)
        f.close()
    }

    @Test
    fun savedGridIsReappliedBeforeLiveAfterColdRestore() = runTest {
        val f = SizingFixture(this, saved = TerminalGrid(120, 40))
        f.controller.start()
        runCurrent()
        assertTrue(f.controller.state.value is TerminalUiState.Live)
        assertEquals(TerminalGrid(120, 40), f.controller.frame.value!!.grid)
        assertEquals(WindowGrid(120u, 40u), f.connection.windowSizes.single().second)
        f.close()
    }

    @Test
    fun textStepsReturningToStartSettleWithoutAnUnnecessaryRemoteEdit() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        // Bigger, then Smaller, within the debounce: back where it was, nothing to send.
        f.controller.stepText(true)
        f.controller.stepText(false)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(GridUpdateState(), f.controller.gridUpdate.value)
        assertEquals(1, f.connection.windowSizes.size)
        // Smaller fails at tmux, and Bigger then steps from it back to the grid tmux shows.
        f.connection.sizeFailure = IllegalStateException("rejected")
        f.controller.stepText(false)
        advanceTimeBy(500)
        runCurrent()
        f.connection.sizeFailure = null
        f.controller.stepText(true)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(TerminalGrid(80, 24), f.persisted.last())
        assertEquals(GridUpdateState(), f.controller.gridUpdate.value)
        assertEquals(
            2,
            f.connection.windowSizes.size,
        ) // return to applied grid only needed a durable intent edit
        f.close()
    }

    @Test
    fun initialSizingRejectsChangedIdentitySessionMissingWindowAndUnconfirmedGeometry() = runTest {
        val changes: List<(SessionSnapshot) -> SessionSnapshot> =
            listOf(
                { it.copy(identity = identity.toCore()) },
                { it.copy(sessionId = 99u) },
                { it.copy(windows = emptyList()) },
                { it.copy(windows = it.windows.map { w -> w.copy(width = 100u, height = 30u) }) },
            )
        for (change in changes) {
            val f = SizingFixture(this)
            f.connection.onWindowSize = {
                val old = f.connection.snapshots.single()
                f.connection.snapshots.clear()
                f.connection.snapshots.add(change(old))
            }
            f.controller.start()
            runCurrent()
            assertFalse(f.controller.state.value is TerminalUiState.Live)
            assertNull(f.controller.frame.value)
            assertEquals(1, f.connection.windowSizes.count { it.third })
            f.close()
            assertEquals(1, f.connection.detaches)
        }
        val f = SizingFixture(this)
        f.connection.sizeFailure = IllegalStateException("pin rejected")
        f.controller.start()
        runCurrent()
        assertTrue(f.controller.state.value is TerminalUiState.Failed)
        assertEquals(listOf(TerminalGrid(80, 24)), f.persisted)
        f.close()
    }

    @Test
    fun invisibleWindowCannotBecomeLiveAndHiddenPaneCannotTakeInputFocus() = runTest {
        for (allHidden in listOf(false, true)) {
            val f = SizingFixture(this, split = true)
            val old = f.connection.snapshots.single()
            f.connection.snapshots.clear()
            f.connection.snapshots.add(
                old.copy(
                    windows =
                        old.windows.map { w ->
                            w.copy(
                                panes =
                                    w.panes.map { it.copy(visible = !allHidden && it.id == 7uL) },
                            )
                        },
                ),
            )
            f.controller.start()
            runCurrent()
            if (allHidden) {
                assertTrue(f.controller.state.value is TerminalUiState.Failed)
                assertTrue(f.connection.windowSizes.isEmpty())
            } else {
                f.controller.focusPane(8u)
                runCurrent()
                assertEquals(7uL, f.controller.binding.value!!.paneId)
                assertEquals(2, f.controller.frame.value!!.panes.size)
            }
            f.close()
        }
    }

    @Test
    fun closeWhilePinningOrReconciliationIsPendingNeverPublishesLateFrame() = runTest {
        for (duringPin in listOf(false, true)) {
            val f = SizingFixture(this, split = true)
            val gate = CompletableDeferred<Unit>()
            if (duringPin) f.connection.sizeGate = gate else f.connection.outputGate = gate
            f.controller.start()
            runCurrent()
            assertTrue(f.controller.state.value is TerminalUiState.Attaching)
            f.controller.close()
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertTrue(f.controller.state.value is TerminalUiState.Closed)
            assertNull(f.controller.frame.value)
            assertEquals(1, f.connection.detaches)
            assertTrue(f.engines.all { it.replaced.isEmpty() && it.closeCalls == 1 })
        }
    }

    @Test
    fun focusCommitSuspensionCannotRetargetClosedOrDisappearedPane() = runTest {
        for (close in listOf(false, true)) {
            val f = SizingFixture(this, split = true)
            f.controller.start()
            runCurrent()
            f.bindingGate = CompletableDeferred()
            f.controller.focusPane(8u)
            runCurrent()
            assertEquals(7uL, f.controller.binding.value!!.paneId)
            if (close) f.controller.close()
            else {
                f.controller.focusPane(7u) // current pane is a no-op while commit is pending
            }
            runCurrent()
            f.bindingGate!!.complete(Unit)
            runCurrent()
            if (close) assertTrue(f.controller.state.value is TerminalUiState.Closed)
            else assertEquals(8uL, f.controller.binding.value!!.paneId)
            f.close()
        }
    }

    @Test
    fun retryableResizeFailureRequestsRecoveryAndReleaseFailureStillDetaches() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        f.connection.sizeFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        f.controller.applySavedGridIntent(TerminalGrid(100, 30))
        advanceTimeBy(500)
        runCurrent()
        assertEquals(true, f.recoveryResults.last())
        assertTrue(f.controller.state.value is TerminalUiState.Reconnecting)
        assertEquals(TerminalGrid(100, 30), f.persisted.last())
        assertEquals(1, f.connection.detaches)
        f.close()
    }

    @Test
    fun perPanePreparationAndPublicationFailuresDiscardRemainingResources() = runTest {
        for (publish in listOf(false, true)) {
            val f = SizingFixture(this, split = true)
            f.controller.start()
            runCurrent()
            if (publish) f.engines[1].publishFailure = IllegalStateException("publish")
            else f.engines[1].prepareFailure = IllegalStateException("prepare")
            f.service.listeners.single().onResyncRequired()
            runCurrent()
            assertTrue(f.controller.state.value is TerminalUiState.Reconnecting)
            assertEquals(if (publish) 0 else 1, f.engines[0].discarded.size)
            assertEquals(if (publish) 1 else 0, f.engines[1].discarded.size)
            f.close()
            assertTrue(f.engines.all { it.closeCalls == 1 })
        }
    }

    @Test
    fun removingInitialPaneKeepsSurvivorEngineAndItsInputOwnership() = runTest {
        val f = SizingFixture(this, split = true)
        f.controller.start()
        runCurrent()
        val old = f.connection.snapshots.single()
        f.connection.snapshots.clear()
        f.connection.snapshots.add(
            old.copy(
                watermark = 6u,
                windows =
                    old.windows.map { w ->
                        w.copy(panes = w.panes.filter { it.id == 8uL })
                    },
            ),
        )
        f.service.listeners.single().onResyncRequired()
        runCurrent()
        assertEquals(8uL, f.controller.binding.value!!.paneId)
        assertEquals(1, f.engines[0].clearCalls)
        f.engines[0].keyboard("old".encodeToByteArray())
        f.engines[1].keyboard("new".encodeToByteArray())
        runCurrent()
        assertEquals(listOf(8uL), f.connection.inputs.map { it.first })
        f.close()
    }

    @Test
    fun textStepAfterExternalTmuxResizeStartsFromDisplayedGeometry() = runTest {
        val f = SizingFixture(this)
        f.controller.start()
        runCurrent()
        val screen = f.connection.snapshots.single()
        f.connection.snapshots.clear()
        f.connection.snapshots.add(
            screen.copy(
                watermark = 6u,
                windows =
                    screen.windows.map { window ->
                        window.copy(
                            width = 100u,
                            height = 40u,
                            panes = window.panes.map { it.copy(width = 100u, height = 40u) },
                        )
                    },
            ),
        )
        f.service.listeners.single().onResyncRequired()
        runCurrent()
        assertEquals(TerminalGrid(100, 40), f.controller.frame.value!!.grid)
        f.controller.stepText(true)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(WindowGrid(91u, 36u), f.connection.windowSizes.last().second)
        // Another client's resize back to 100x40: the same step asks again, though it is the grid
        // last asked for.
        f.connection.snapshots.clear()
        f.connection.snapshots.add(
            screen.copy(
                watermark = 7u,
                windows =
                    screen.windows.map { window ->
                        window.copy(
                            width = 100u,
                            height = 40u,
                            panes = window.panes.map { it.copy(width = 100u, height = 40u) },
                        )
                    },
            ),
        )
        f.service.listeners.single().onResyncRequired()
        runCurrent()
        assertEquals(TerminalGrid(100, 40), f.controller.frame.value!!.grid)
        val sent = f.connection.windowSizes.size
        f.controller.stepText(true)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(sent + 1, f.connection.windowSizes.size)
        assertEquals(WindowGrid(91u, 36u), f.connection.windowSizes.last().second)
        f.close()
    }

    @Test
    fun directClaimUnpinAndConfirmLivePinCoverStaleAndMismatchBranches() = runTest {
        val conn = FakeConnection(snapshot())
        var current = true
        val sizing =
            WindowSizing(
                grid = TerminalGrid(80, 24),
                tasks = this.backgroundScope,
                tile =
                    object : WindowSizing.Tile {
                        override val live = true
                        override val snapshotInstalled = true
                        override val editingPanes = false
                        override val switchingWindow = false
                        override val generation = 1L
                        override val connection: TerminalConnection? = conn
                        override val routeClosed = false
                        override val outputWanted = true
                        override val presentationForeground = true
                        override val boundWindowId: ULong? = 2u
                        override val canAcquirePin = true
                        override val frameGrid: TerminalGrid? = TerminalGrid(80, 24)
                        override val snapshotInstalls = 1L

                        override suspend fun commitGrid(grid: TerminalGrid) = Unit

                        override fun isCurrentConnection(
                            generation: Long,
                            connection: TerminalConnection,
                        ) = current

                        override suspend fun reseed(generation: Long, needed: () -> Boolean) = Unit

                        override fun fail(
                            generation: Long,
                            connection: TerminalConnection,
                            message: String,
                            retryable: Boolean,
                            gone: TargetLoss?,
                        ) = Unit
                    },
            )
        // unpin with neither lease nor claim is a no-op; confirmLivePin without a pending pin is
        // false.
        sizing.unpin(conn)
        assertTrue(conn.windowSizes.isEmpty())
        assertFalse(sizing.confirmLivePin(TerminalGrid(80, 24), WindowGrid(80u, 24u)))

        // Stale connection during claimWindow does not record a passive claim.
        current = false
        sizing.claimWindow(1L, conn, 2u)
        assertFalse(sizing.isClaimed(conn))

        // Live pin confirmation rejects a confirmed grid mismatch and succeeds on exact match.
        current = true
        val actual = sizing.pinKnownWindow(1L, conn, 2u)
        assertEquals(WindowGrid(80u, 24u), actual)
        assertFalse(sizing.confirmLivePin(TerminalGrid(80, 24), WindowGrid(79u, 24u)))
        assertFalse(sizing.confirmLivePin(TerminalGrid(79, 24), WindowGrid(80u, 24u)))
        assertTrue(sizing.confirmLivePin(TerminalGrid(80, 24), WindowGrid(80u, 24u)))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class SizingFixture(
    scope: TestScope,
    split: Boolean = false,
    initial: TerminalGrid = TerminalGrid(80, 24),
    saved: TerminalGrid? = null,
) {
    val engines = mutableListOf<FakeTerminalEngine>()
    val service = FakeTerminalService()
    private val screen =
        snapshot().let { screen ->
            screen.copy(
                windows =
                    screen.windows.map { window ->
                        window.copy(
                            layoutToken = if (split) "split" else "single",
                            dividers =
                                if (split) listOf(PaneDivider(0u, true, 39u, 0u, 24u, true))
                                else emptyList(),
                            width = initial.columns.toUShort(),
                            height = initial.rows.toUShort(),
                            panes =
                                if (split)
                                    listOf(
                                        window.panes.single().copy(width = 39u),
                                        window.panes.single().copy(id = 8u, x = 40u, width = 40u),
                                    )
                                else
                                    window.panes.map {
                                        it.copy(
                                            width = initial.columns.toUShort(),
                                            height = initial.rows.toUShort(),
                                        )
                                    },
                        )
                    },
            )
        }
    val connection = FakeConnection(screen).also { service.connections += it }
    val persisted = mutableListOf<TerminalGrid>()
    var persistFailure: Exception? = null
    var persistGate: CompletableDeferred<Unit>? = null
    var bindingFailure: Exception? = null
    var bindingGate: CompletableDeferred<Unit>? = null
    /** What the controller reports to its recovery owner, in order. */
    val recoveryResults = mutableListOf<Boolean?>()
    private val owner =
        FakeTileOwner(
            scope.backgroundScope,
            recoveryResults::add,
            bindings = {
                bindingGate?.await()
                bindingFailure?.let { throw it }
            },
            grids = { grid ->
                persistGate?.await()
                persistFailure?.let { throw it }
                persisted += grid
            },
        )
    val controller =
        TerminalController(
                host(),
                42u,
                tileTarget(grid = saved),
                owner,
                NoTileEnergy,
                service,
                TerminalEngineFactory { input ->
                    FakeTerminalEngine().also {
                        it.onInput = input
                        engines += it
                    }
                },
                Programs.all,
                scope.backgroundScope,
                StandardTestDispatcher(scope.testScheduler),
                detachDispatcher = StandardTestDispatcher(scope.testScheduler),
                freshLiveReporter = {},
            )
            .also { owner.controller = it }
    private val scheduler = scope.testScheduler

    fun close() {
        controller.close()
        scheduler.runCurrent()
    }
}
