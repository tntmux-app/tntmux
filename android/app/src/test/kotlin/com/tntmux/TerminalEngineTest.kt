package com.tntmux

import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.ModifierLatch
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.workspace.LatchingModifierManager
import com.tntmux.core.workspace.TerminalResourceOwner
import com.tntmux.core.workspace.prepareTerminalBaseline
import com.tntmux.ffi.CursorState
import com.tntmux.ffi.CursorStyle
import com.tntmux.ffi.PaneSnapshot
import com.tntmux.terminal.engine.dispatchTerminalExtraKey
import org.connectbot.terminal.VTermKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Executes production replay/command selection; only JNI resource operations are recorded. */
class TerminalEngineTest {
    @Test
    fun snapshotReplayUsesFreshSizedResourceExactRowSeparatorsAndTrailingDeltas() {
        // tmux's cursor follows the rows and precedes the deltas, which continue from it.
        val cursors =
            listOf(
                null to null,
                CursorState(5u, 3u, false, true, true) to "\u001b[4;6H\u001b[?25l\u001b[?1h\u001b=",
                CursorState(0u, 23u, true, false, false) to "\u001b[24;1H",
                // A pending wrap (x == width) is restored at the last column.
                CursorState(80u, 3u, true, false, false) to "\u001b[4;80H",
                CursorState(0u, 0u, true, false, false, CursorStyle.BLINKING_BLOCK) to
                    "\u001b[1;1H\u001b[1 q",
                CursorState(0u, 0u, true, false, false, CursorStyle.STEADY_BLOCK) to
                    "\u001b[1;1H\u001b[2 q",
                CursorState(0u, 0u, true, false, false, CursorStyle.BLINKING_UNDERLINE) to
                    "\u001b[1;1H\u001b[3 q",
                CursorState(0u, 0u, true, false, false, CursorStyle.STEADY_UNDERLINE) to
                    "\u001b[1;1H\u001b[4 q",
                CursorState(0u, 0u, true, false, false, CursorStyle.BLINKING_BAR) to
                    "\u001b[1;1H\u001b[5 q",
                CursorState(0u, 0u, true, false, false, CursorStyle.STEADY_BAR) to
                    "\u001b[1;1H\u001b[6 q",
            )
        for (rows in listOf(emptyList(), listOf("one"), listOf("one", "", "three"))) {
            for ((delta, cursor) in
                listOf("", "\u001b[?2004lafter").flatMap { delta -> cursors.map { delta to it } }) {
                val resource = ReplayResource()
                val dimensions = mutableListOf<Pair<Int, Int>>()
                val pane =
                    pane(rows.map(String::encodeToByteArray), delta.encodeToByteArray())
                        .copy(cursor = cursor.first)
                val baseline =
                    prepareTerminalBaseline(
                        pane,
                        { height, width ->
                            dimensions += height to width
                            resource
                        },
                        ReplayResource::write,
                        ReplayResource::close,
                    )
                assertEquals(listOf(24 to 80), dimensions)
                assertSame(resource, baseline.resource)
                val expected = mutableListOf<String>()
                rows.forEachIndexed { index, row ->
                    expected += row
                    if (index != rows.lastIndex) expected += "\r\n"
                }
                cursor.second?.let { expected += it }
                if (delta.isNotEmpty()) expected += delta
                assertEquals(expected, resource.writes.map(ByteArray::decodeToString))
                assertEquals(0, resource.closes)
                assertEquals(delta.isEmpty(), baseline.pasteModeTracker.useBracketedPaste)
                val owner = TerminalResourceOwner<ReplayResource>(ReplayResource::close)
                assertNull(owner.resource.value)
                assertTrue(owner.publish(baseline))
                assertSame(resource, owner.resource.value)
                assertEquals(delta.isEmpty(), owner.useBracketedPaste)
                owner.close()
                assertEquals(1, resource.closes)
            }
        }
    }

    @Test
    fun degenerateDimensionsAreClampedAndReplayNeverReusesAnOldBaseline() {
        val resources = mutableListOf<ReplayResource>()
        val dimensions = mutableListOf<Pair<Int, Int>>()
        val create: (Int, Int) -> ReplayResource = { rows, columns ->
            dimensions += rows to columns
            ReplayResource().also(resources::add)
        }
        val first =
            prepareTerminalBaseline(
                pane(listOf("\u001b[?2004lold".encodeToByteArray())),
                create,
                ReplayResource::write,
                ReplayResource::close,
            )
        val next =
            prepareTerminalBaseline(
                pane(emptyList()).copy(width = 0u, height = 0u),
                create,
                ReplayResource::write,
                ReplayResource::close,
            )
        assertEquals(listOf(24 to 80, 1 to 1), dimensions)
        assertNotSame(first.resource, next.resource)
        assertFalse(first.pasteModeTracker.useBracketedPaste)
        assertTrue(next.pasteModeTracker.useBracketedPaste)
        assertTrue(next.resource.writes.isEmpty())
        val owner = TerminalResourceOwner<ReplayResource>(ReplayResource::close)
        owner.publish(first)
        owner.publish(next)
        assertEquals(listOf(1, 0), resources.map { it.closes })
        owner.close()
        assertEquals(listOf(1, 1), resources.map { it.closes })
    }

    @Test
    fun rowSeparatorAndDeltaFailuresCloseOnlyTheUnpublishedReplacementOnce() {
        val pane =
            pane(
                listOf("first".encodeToByteArray(), "second".encodeToByteArray()),
                "delta".encodeToByteArray(),
            )
        for (failAt in 0..3) {
            val resource = ReplayResource()
            val failure = IllegalStateException("write $failAt")
            var attempts = 0
            val observed =
                try {
                    prepareTerminalBaseline(
                        pane,
                        { _, _ -> resource },
                        { target, bytes ->
                            assertSame(resource, target)
                            if (attempts++ == failAt) throw failure
                            target.write(bytes)
                        },
                        ReplayResource::close,
                    )
                    fail("partial baseline must not escape")
                    null
                } catch (error: IllegalStateException) {
                    error
                }
            assertSame(failure, observed)
            assertEquals(failAt + 1, attempts)
            assertEquals(failAt, resource.writes.size)
            assertEquals(1, resource.closes)
        }
    }

    @Test
    fun factoryFailureDoesNotWriteCloseOrPublishANonexistentResource() {
        val original = IllegalStateException("allocation failed")
        val error =
            try {
                prepareTerminalBaseline<ReplayResource>(
                    pane(emptyList()),
                    { _, _ -> throw original },
                    { _, _ -> fail("no resource to write") },
                    { fail("no resource to close") },
                )
                fail("allocation failure must propagate")
                null
            } catch (failure: IllegalStateException) {
                failure
            }
        assertSame(original, error)
    }

    @Test
    fun everyExtraKeySelectsExactNativeOperationAndCtrlIsOneShot() {
        // Pinned native operations: libvterm keys, or codepoints for the symbol row.
        val expected =
            mapOf(
                ExtraKey.ESCAPE to ("key" to VTermKey.ESCAPE),
                ExtraKey.TAB to ("key" to VTermKey.TAB),
                ExtraKey.ENTER to ("key" to VTermKey.ENTER),
                ExtraKey.BACKSPACE to ("key" to VTermKey.BACKSPACE),
                ExtraKey.INSERT to ("key" to VTermKey.INS),
                ExtraKey.DELETE to ("key" to VTermKey.DEL),
                ExtraKey.UP to ("key" to VTermKey.UP),
                ExtraKey.DOWN to ("key" to VTermKey.DOWN),
                ExtraKey.LEFT to ("key" to VTermKey.LEFT),
                ExtraKey.RIGHT to ("key" to VTermKey.RIGHT),
                ExtraKey.HOME to ("key" to VTermKey.HOME),
                ExtraKey.END to ("key" to VTermKey.END),
                ExtraKey.PAGE_UP to ("key" to VTermKey.PAGEUP),
                ExtraKey.PAGE_DOWN to ("key" to VTermKey.PAGEDOWN),
            ) +
                (1..12).associate { n ->
                    ExtraKey.valueOf("F$n") to ("key" to VTermKey.FUNCTION_0 + n)
                } +
                "-/|\\~`_:;'\"<>{}[]()=+*&^%$#@!?,."
                    .map { c ->
                        ExtraKey.entries.single { it.characterCode == c.code } to
                            ("character" to c.code)
                    }
        assertEquals(ExtraKey.entries.toSet(), expected.keys)
        assertEquals(32, ExtraKey.entries.count { it.characterCode != null })
        for ((key, command) in expected) for (mask in 0..7) {
            val modifiers = LatchingModifierManager()
            TerminalModifier.entries
                .filter { mask and it.mask != 0 }
                .forEach { modifiers.toggle(it, lock = false) }
            if (mask == 4) assertTrue(modifiers.isCtrlActive())
            val calls = mutableListOf<Triple<String, Int, Int>>()
            dispatchTerminalExtraKey(
                key,
                modifiers,
                { m, code -> calls += Triple("key", m, code) },
                { m, code -> calls += Triple("character", m, code) },
            )
            assertEquals(listOf(Triple(command.first, mask, command.second)), calls)
            // One-shot latches are spent by the key.
            assertFalse(modifiers.isCtrlActive())
            assertFalse(modifiers.isAltActive())
            assertFalse(modifiers.isShiftActive())
            assertEquals(ModifierLatch(), modifiers.latch.value)
            // Locked latches apply to every following key until unlocked.
            TerminalModifier.entries
                .filter { mask and it.mask != 0 }
                .forEach { modifiers.toggle(it, lock = true) }
            repeat(2) {
                calls.clear()
                dispatchTerminalExtraKey(
                    key,
                    modifiers,
                    { m, code -> calls += Triple("key", m, code) },
                    { m, code -> calls += Triple("character", m, code) },
                )
                assertEquals(listOf(Triple(command.first, mask, command.second)), calls)
            }
            modifiers.clear()
            calls.clear()
            dispatchTerminalExtraKey(
                key,
                modifiers,
                { m, code -> calls += Triple("key", m, code) },
                { m, code -> calls += Triple("character", m, code) },
            )
            assertEquals(listOf(Triple(command.first, 0, command.second)), calls)
        }
    }

    private fun pane(rows: List<ByteArray>, deltas: ByteArray = byteArrayOf()) =
        PaneSnapshot(7u, 0u, 0u, 80u, 24u, false, rows, deltas)
}

private class ReplayResource {
    val writes = mutableListOf<ByteArray>()
    var closes = 0

    fun write(bytes: ByteArray) {
        check(closes == 0)
        writes += bytes.copyOf()
    }

    fun close() {
        closes++
        check(closes == 1)
    }
}
