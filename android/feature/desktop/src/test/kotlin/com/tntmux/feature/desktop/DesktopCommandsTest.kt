package com.tntmux.feature.desktop

import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.SHORTCUT_ALT
import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SHORTCUT_META
import com.tntmux.core.input.SHORTCUT_SHIFT
import com.tntmux.core.testing.CollectionFixture
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.core.workspace.TmuxManageKind
import com.tntmux.core.workspace.manage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** What keys can be bound to: the actions, and where each goes next. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class DesktopCommandsTest {
    private val testResources
        get() = RuntimeEnvironment.getApplication().resources

    @Test
    fun thePaletteFindsCommandsByTheirWordsAndRunsTheChosenOne() = runTest {
        val all = testResources.paletteCommands("", live = true)
        assertEquals(BindingAction.entries.size - 2 + TmuxManageKind.entries.size, all.size)
        assertTrue(
            "not itself, nor the keyboard (the drawer's)",
            all.none {
                (it as? PaletteCommand.Action)?.action in
                    setOf(BindingAction.PALETTE, BindingAction.KEYBOARD)
            },
        )
        assertEquals(
            listOf("Kill window…", "Kill session…"),
            testResources.paletteCommands("KILL \t win", true).map {
                testResources.commandLabel(it)
            } +
                testResources.paletteCommands("kill\u00a0sess", true).map {
                    testResources.commandLabel(it)
                },
        )
        assertEquals(
            listOf("Next tmux window", "Next tile"),
            testResources.paletteCommands("next", true).map {
                testResources.commandLabel(it)
            },
        )
        assertEquals(
            listOf("Paste clipboard"),
            testResources.paletteCommands("paste", true).map { testResources.commandLabel(it) },
        )
        assertEquals(
            listOf("Clear tile focus"),
            testResources.paletteCommands("clear focus", true).map {
                testResources.commandLabel(it)
            },
        )
        assertTrue(
            "without a live focused tile, no palette commands",
            testResources.paletteCommands(" ", live = false).isEmpty(),
        )
        assertTrue(testResources.paletteCommands("no such command", true).isEmpty())
        assertTrue(
            "Exit tmux mode appears only while in a tmux mode",
            testResources.paletteCommands("exit tmux", live = true, inTmuxMode = false).isEmpty(),
        )
        assertEquals(
            listOf("Exit tmux mode"),
            testResources.paletteCommands("exit tmux", live = true, inTmuxMode = true).map {
                testResources.commandLabel(it)
            },
        )
        assertTrue(
            "Exit tmux mode needs a live focused tile",
            testResources.paletteCommands("exit tmux", live = false, inTmuxMode = true).isEmpty(),
        )
        // A chosen command closes the palette and runs: an action on the desktop, or one of the
        // tmux renames and kills on the focused tile.
        val f =
            CollectionFixture(
                this,
                twoTileCollection().copy(focusedTileId = "a"),
            )
        f.owner.foregroundEntry()
        runCurrent()
        val ran = mutableListOf<BindingAction>()
        val popups = DesktopPopups({}, {}, {}, {}, {}, runAction = { ran += it })
        val choose = paletteCommand(f.owner, popups)
        popups.palette = true
        choose(PaletteCommand.Action(BindingAction.NEXT_TILE))
        assertEquals(listOf(BindingAction.NEXT_TILE), ran)
        assertFalse(popups.palette)
        popups.palette = true
        choose(PaletteCommand.Manage(TmuxManageKind.KILL_SESSION))
        assertFalse(popups.palette)
        assertEquals(
            "a" to TmuxManageKind.KILL_SESSION,
            popups.manage!!.tileId to popups.manage!!.kind,
        )
        val controllerA = f.owner.controller("a")!!
        val paneA =
            (controllerA.state.value as com.tntmux.core.workspace.TerminalUiState.Live).paneId
        val connIndex = f.raw.connections.indexOfFirst { it.snapshots.first().sessionId == 42uL }
        val watermark = f.raw.connections[connIndex].snapshots.last().watermark
        f.raw.listeners[connIndex].onPaneCommand(
            watermark + 1u,
            paneA,
            com.tntmux.core.workspace.PaneCommand("agy", true, "copy-mode"),
            watermark,
        )
        runCurrent()
        popups.palette = true
        choose(PaletteCommand.ExitTmuxMode)
        runCurrent()
        assertFalse(popups.palette)
        assertEquals(listOf(paneA), f.raw.connections[connIndex].modeExits)
        // With no focused tile, the tmux renames and kills have nothing to act on.
        popups.manage = null
        assertTrue(f.owner.clearFocus().also { runCurrent() }.await())
        choose(PaletteCommand.Manage(TmuxManageKind.KILL_WINDOW))
        assertNull(popups.manage)
        f.finish()
    }

    @Test
    @Config(qualifiers = "tr")
    fun paletteSearchFoldsTheQueryUsingTheDisplayedLanguage() {
        val commands = testResources.paletteCommands("KİLL", true)
        assertTrue(
            commands.any { it is PaletteCommand.Manage && it.kind == TmuxManageKind.KILL_WINDOW },
        )
    }

    @Test
    fun tmuxsPrefixChordsRunItsDefaultBindingsAsTheAppDoesThem() {
        assertTrue(isPrefix(android.view.KeyEvent.KEYCODE_B, SHORTCUT_CTRL))
        assertFalse(isPrefix(android.view.KeyEvent.KEYCODE_B, SHORTCUT_CTRL or SHORTCUT_SHIFT))
        assertFalse(isPrefix(android.view.KeyEvent.KEYCODE_B, 0))
        assertFalse(isPrefix(android.view.KeyEvent.KEYCODE_A, SHORTCUT_CTRL))
        fun action(char: Char) = (prefixCommand(char.code, 0) as PaletteCommand.Action).action
        fun manage(char: Char) = (prefixCommand(char.code, 0) as PaletteCommand.Manage).kind
        assertEquals(
            listOf(
                BindingAction.NEW_WINDOW,
                BindingAction.NEXT_WINDOW,
                BindingAction.PREVIOUS_WINDOW,
                BindingAction.SPLIT_BESIDE,
                BindingAction.SPLIT_BELOW,
                BindingAction.ZOOM_PANE,
                BindingAction.PALETTE,
                BindingAction.PALETTE,
            ),
            "cnp%\"z:?".map(::action),
        )
        assertEquals(
            listOf(
                TmuxManageKind.KILL_PANE,
                TmuxManageKind.KILL_WINDOW,
                TmuxManageKind.RENAME_WINDOW,
                TmuxManageKind.RENAME_SESSION,
            ),
            "x&,$".map(::manage),
        )
        assertNull("unbound: dropped, as tmux drops it", prefixCommand('q'.code, 0))
        assertNull(prefixCommand(0, 0))
        assertEquals(
            "Shift is part of the character",
            BindingAction.SPLIT_BESIDE,
            (prefixCommand('%'.code, SHORTCUT_SHIFT) as PaletteCommand.Action).action,
        )
        for (held in
            listOf(SHORTCUT_CTRL, SHORTCUT_ALT, SHORTCUT_META, SHORTCUT_CTRL or SHORTCUT_SHIFT)) {
            assertNull("C-b C-c is no default binding", prefixCommand('c'.code, held))
        }
    }
}
