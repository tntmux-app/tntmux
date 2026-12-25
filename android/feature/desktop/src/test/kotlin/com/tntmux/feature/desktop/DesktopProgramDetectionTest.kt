package com.tntmux.feature.desktop

import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.key
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.tntmux.core.model.key
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.testing.writeOutput
import com.tntmux.core.workspace.PaneCommand
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.ffi.CloseReason
import com.tntmux.programs.Codex
import com.tntmux.terminal.termlib.watchedLineForTesting
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Real Compose semantics/actions on one pinned, offline local Android runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class DesktopProgramDetectionTest : DesktopComposeHostTest() {
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aTilesChipNamesItsPanesProgramWhichProgramOverridesAndTheSettingTurnsOff() {
        // Program plugins (docs/program-plugins.md, "Detection, overrides, and the title bar"): the
        // chip names the
        // program tmux reports for the pane taking keys, as TalkBack reads it too; Program… chooses
        // Off or another for
        // that pane while its command runs; Settings › Keyboard › Recognize programs turns every
        // label off.
        val manager =
            activity
                .get()
                .getSystemService(android.view.accessibility.AccessibilityManager::class.java)
        shadowOf(manager).setEnabled(true)
        shadowOf(manager).setTouchExplorationEnabled(true)
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        fun chip() = compose.runOnUiThread {
            view!!.accessibilityProvider.nodesForTesting.single { it.key == "chip:a" }.text
        }
        fun until(condition: () -> Boolean) =
            compose.waitUntil(3_000) {
                frame()
                condition()
            }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(800, 600))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
            }
            fun openMenu() = compose.runOnUiThread {
                view!!.accessibilityProvider.let {
                    it.performAction(
                        it.idForTesting("chip:a"),
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK,
                        null,
                    )
                }
            }
            until {
                compose.runOnUiThread {
                    view!!.accessibilityProvider.nodesForTesting.any { it.key == "chip:a" }
                }
            }
            // Offline, a tile has no pane to choose for: its menu offers no Program…, and its
            // dialog would wait.
            openMenu()
            compose.onNode(hasTestTag("Title bar color a")).assertExists()
            compose.onNode(hasTestTag("Program a")).assertDoesNotExist()
            compose.runOnUiThread {
                view!!.popups.menu = null
                view!!.popups.programming = "a"
            }
            compose.onNodeWithText("Waiting for tmux to report this pane's program.").assertExists()
            compose
                .onNode(hasTestTag("Program auto"))
                .assertIsSelected()
                .assert(hasText("None recognised"))
            compose.onNodeWithText("Close").performClick()
            compose.runOnUiThread { f.owner.resume() }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.owner.controller("a")?.state?.value is TerminalUiState.Live
            }
            frame()
            val title = chip()
            val controller = f.owner.controller("a")!!
            val pane = (controller.state.value as TerminalUiState.Live).paneId
            val connection =
                f.raw.connections.indexOfLast { it.snapshots.first().sessionId == 42uL }
            val listener = f.raw.listeners[connection]
            var sequence = f.raw.connections[connection].snapshots.last().watermark
            fun report(
                command: String,
                inMode: Boolean = false,
                mode: String? = null,
            ) = compose.runOnUiThread {
                sequence += 1u
                listener.onPaneCommand(sequence, pane, PaneCommand(command, inMode, mode))
            }
            // Program…, from the tile's menu: nothing to choose until tmux reports the pane's
            // program, which the open
            // dialog then shows.
            fun programDialog() {
                openMenu()
                compose.onNode(hasTestTag("Program a")).performScrollTo().performClick()
            }
            programDialog()
            compose.onNodeWithText("Waiting for tmux to report this pane's program.").assertExists()
            compose.onNode(hasTestTag("Program off")).assertIsNotEnabled()
            report("codex")
            until {
                compose
                    .onAllNodesWithText(
                        "What this pane's program is taken to be, while the same command runs in it.",
                    )
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNode(hasTestTag("Program auto")).assertIsSelected().assert(hasText("Codex"))
            compose.onNode(hasTestTag("Program off")).assertIsEnabled()
            compose.onNodeWithText("Close").performClick()
            until { chip() == "Codex  $title" }
            // With Keyboard suggestions, its input box is the keyboard's line, its rows read as
            // Codex wraps them, where
            // termlib alone would read the cursor's row (docs/program-plugins.md, "Where it plugs
            // in"): a first row
            // that holds all but the last word, its text 3 cells short of the pane's width.
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(keyboardSuggestions = true) }.await())
            }
            val engine = controller.frame.value!!.panes.single().engine
            val words =
                "one two"
                    .padEnd(
                        compose.runOnUiThread { engine.emulator.value!!.dimensions.columns } - 3,
                        'o',
                    )
            val box = "\u001b[2J\u001b[H› $words\r\n  three".toByteArray()
            runBlocking { engine.writeOutput(box) }
            fun watched() = compose.runOnUiThread { view!!.glView.watchedLineForTesting() }
            until { watched() == "$words three" }
            // Off for this pane while it runs codex, then a plugin: the keyboard reads the same
            // screen again, as termlib does.
            programDialog()
            compose.onNode(hasTestTag("Program off")).performClick()
            until { chip() == title }
            until { watched() == "  three" }
            compose.runOnIdle { assertNull(view!!.popups.programming) }
            compose.runOnUiThread { view!!.popups.programming = "a" }
            compose.onNode(hasTestTag("Program off")).assertIsSelected()
            compose.onNode(hasTestTag("Program vim")).performScrollTo().performClick()
            until { chip() == "Vim  $title" }
            // Another program in the pane is recognized afresh, and codex again too: the choice
            // went with its command.
            report("less")
            until { chip() == "Pager  $title" }
            report("codex")
            until { chip() == "Codex  $title" }
            // In tmux's copy mode, tmux has the keys, whatever was chosen; the choice holds while
            // codex runs. Program… explains the mode, turns off radio rows, omits tmux-mode as a
            // manual choice, and offers Exit tmux mode (alongside the tile banner, tile menu, and
            // Command Palette).
            programDialog()
            compose.onNode(hasTestTag("Program tmux-mode")).assertDoesNotExist()
            compose.onNode(hasTestTag("Program vim")).performScrollTo().performClick()
            until { chip() == "Vim  $title" }
            report("codex", inMode = true, mode = "copy-mode")
            until { chip() == "tmux mode  $title" }
            val conn = f.raw.connections[connection]
            // Banner appears on the tile and tapping Exit tmux mode exits the mode.
            until {
                compose.runOnUiThread {
                    view!!.painted.tiles["a"]?.controls?.any {
                        it.second == TileControl(TileAction.EXIT_TMUX_MODE)
                    } == true
                }
            }
            assertTrue(
                compose.runOnUiThread {
                    view!!.painted.tiles["a"]?.texts?.any {
                        it.text.startsWith("tmux copy mode is active.")
                    } == true
                },
            )
            val bannerExit = compose.runOnUiThread {
                view!!
                    .painted
                    .tiles
                    .getValue("a")
                    .controls
                    .first { it.second.action == TileAction.EXIT_TMUX_MODE }
                    .first
            }
            tap(
                view!!,
                bannerExit.left + bannerExit.width / 2f,
                bannerExit.top + bannerExit.height / 2f,
            )
            until { conn.modeExits.size == 1 }
            assertEquals(listOf(pane), conn.modeExits)
            // Tile menu offers Exit tmux mode at the top.
            openMenu()
            compose.onNode(hasTestTag("Exit tmux mode a")).performClick()
            until { conn.modeExits.size == 2 }
            // Program… locks Off / plugins while in tmux mode and offers Exit tmux mode.
            programDialog()
            compose
                .onNodeWithText(
                    "tmux copy mode is active on tmux. tmux takes your keys instead of your program, so Program choices can't unblock typing. Exit tmux mode to type into your program again.",
                )
                .assertExists()
            compose.onNode(hasTestTag("Program off")).assertIsNotEnabled()
            compose.onNode(hasTestTag("Program vim")).assertIsNotEnabled()
            compose.onNode(hasTestTag("Program exit tmux mode")).performClick()
            until { conn.modeExits.size == 3 }
            assertNull(compose.runOnUiThread { view!!.popups.programming })
            // Command Palette lists Exit tmux mode while in tmux mode.
            compose.runOnUiThread { view!!.popups.palette = true }
            compose.onNode(hasTestTag("Command Exit tmux mode")).performClick()
            until { conn.modeExits.size == 4 }
            // Turning off Recognize programs still keeps the tmux-mode banner visible, and
            // Program… still prioritizes the tmux-mode notice and Exit tmux mode action.
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(recognizePrograms = false) }.await())
            }
            until { chip() == title }
            assertTrue(
                compose.runOnUiThread {
                    view!!.painted.tiles["a"]?.controls?.any {
                        it.second == TileControl(TileAction.EXIT_TMUX_MODE)
                    } == true
                },
            )
            compose.runOnUiThread { view!!.popups.programming = "a" }
            compose
                .onNodeWithText(
                    "tmux copy mode is active on tmux. tmux takes your keys instead of your program, so Program choices can't unblock typing. Exit tmux mode to type into your program again.",
                )
                .assertExists()
            compose.onNode(hasTestTag("Program exit tmux mode")).assertExists()
            compose.onNodeWithText("Close").performClick()
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(recognizePrograms = true) }.await())
            }
            until { chip() == "tmux mode  $title" }
            // Leaving tmux mode while Program… stays open unlocks the radio rows live.
            compose.runOnUiThread { view!!.popups.programming = "a" }
            compose.onNode(hasTestTag("Program off")).assertIsNotEnabled()
            compose.onNode(hasTestTag("Program exit tmux mode")).assertExists()
            report("codex")
            until {
                compose
                    .onAllNodesWithText(
                        "What this pane's program is taken to be, while the same command runs in it.",
                    )
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNode(hasTestTag("Program off")).assertIsEnabled()
            compose.onNode(hasTestTag("Program exit tmux mode")).assertDoesNotExist()
            compose.onNodeWithText("Close").performClick()
            until { chip() == "Vim  $title" }
            until {
                compose.runOnUiThread {
                    view!!.painted.tiles["a"]?.controls?.none {
                        it.second == TileControl(TileAction.EXIT_TMUX_MODE)
                    } == true
                }
            }
            // Automatic recognises it again.
            compose.runOnUiThread { view!!.popups.programming = "a" }
            compose.onNode(hasTestTag("Program vim")).assertIsSelected()
            compose.onNode(hasTestTag("Program auto")).performScrollTo().performClick()
            until { chip() == "Codex  $title" }
            until { watched() == "$words three" }
            // Keys moved to tile b, whose program tmux hasn't reported, read the same box there as
            // termlib does; back on a,
            // through Codex's plugin again.
            val other = f.owner.controller("b")!!
            until { other.frame.value != null }
            runBlocking { other.frame.value!!.panes.single().engine.writeOutput(box) }
            runBlocking { assertTrue(f.owner.focus("b").await()) }
            until { watched() == "  three" }
            runBlocking { assertTrue(f.owner.focus("a").await()) }
            until { watched() == "$words three" }
            // Off in Settings: no label, and Program… says why and chooses nothing.
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(recognizePrograms = false) }.await())
            }
            until { chip() == title }
            // The tile's keys follow the setting too, as each key's quiet gap before Enter
            // (docs/program-plugins.md,
            // "Where it plugs in").
            assertNull(compose.runOnUiThread { controller.programs.plugin(pane) })
            compose.runOnUiThread { view!!.popups.programming = "a" }
            compose
                .onNodeWithText("Recognize programs is off in Settings › Keyboard.")
                .assertExists()
            compose.onNode(hasTestTag("Program vim")).assertIsNotEnabled()
            compose.onNodeWithText("Close").performClick()
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(recognizePrograms = true) }.await())
            }
            until { chip() == "Codex  $title" }
            assertSame(Codex, compose.runOnUiThread { controller.programs.plugin(pane) })
            // Reconnecting, no pane takes its keys: `Program…` waits for tmux again.
            compose.runOnUiThread {
                f.checkGate = CompletableDeferred()
                listener.onClosed(CloseReason.TRANSPORT_LOST)
            }
            until { controller.state.value is TerminalUiState.Reconnecting }
            compose.runOnUiThread { view!!.popups.programming = "a" }
            compose.onNodeWithText("Waiting for tmux to report this pane's program.").assertExists()
            compose.onNodeWithText("Close").performClick()
            compose.runOnUiThread { f.checkGate!!.complete(Unit) }
            until { controller.state.value is TerminalUiState.Live }
            // A closed tile's dialog closes with it.
            compose.runOnUiThread { view!!.popups.programming = "a" }
            compose.onNodeWithText("Close").assertExists()
            runBlocking { assertTrue(f.owner.closeTile("a").await()) }
            until { compose.runOnUiThread { view!!.popups.programming } == null }
            compose.onNodeWithText("Close").assertDoesNotExist()
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aProgramsBoxOnThePaneTakingKeysNamesItWhereItsCommandDoesnt() {
        // The screen of the pane that takes keys is evidence of its program where tmux's name for
        // it isn't final
        // (docs/program-plugins.md, "Detection, overrides, and the title bar"). Claude Code's box
        // under npm's `node`
        // names the program, and the box's line becomes the keyboard's. With Claude Code's titles
        // off, the box names it
        // only while the box shows, as under a shell: once a screen without the box stays, tmux's
        // name comes back.
        val manager =
            activity
                .get()
                .getSystemService(android.view.accessibility.AccessibilityManager::class.java)
        shadowOf(manager).setEnabled(true)
        shadowOf(manager).setTouchExplorationEnabled(true)
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        fun chip() = compose.runOnUiThread {
            view!!.accessibilityProvider.nodesForTesting.single { it.key == "chip:a" }.text
        }
        fun until(condition: () -> Boolean) =
            compose.waitUntil(3_000) {
                frame()
                condition()
            }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(800, 600))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.owner.controller("a")?.state?.value is TerminalUiState.Live
            }
            until {
                compose.runOnUiThread {
                    view!!.accessibilityProvider.nodesForTesting.any { it.key == "chip:a" }
                }
            }
            val title = chip()
            val controller = f.owner.controller("a")!!
            val pane = (controller.state.value as TerminalUiState.Live).paneId
            val connection =
                f.raw.connections.indexOfLast { it.snapshots.first().sessionId == 42uL }
            val listener = f.raw.listeners[connection]
            var sequence = f.raw.connections[connection].snapshots.last().watermark
            fun report(
                command: String,
                inMode: Boolean = false,
                mode: String? = null,
            ) = compose.runOnUiThread {
                sequence += 1u
                listener.onPaneCommand(sequence, pane, PaneCommand(command, inMode, mode))
            }
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(keyboardSuggestions = true) }.await())
            }
            val engine = controller.frame.value!!.panes.single().engine
            fun write(text: String) = runBlocking { engine.writeOutput(text.toByteArray()) }
            fun watched() = compose.runOnUiThread { view!!.glView.watchedLineForTesting() }
            val rule = "─".repeat(20)
            val claude =
                "\u001b[2J\u001b[H● Done.\r\n$rule\r\n❯\u00a0hello\r\n$rule\r\n  ? for shortcuts\u001b[3;8H"
            report("node")
            until { chip() == title }
            write(claude)
            until { chip() == "Claude Code  $title" }
            until { watched() == "hello" }
            // Program…'s Automatic row names it.
            compose.runOnUiThread { view!!.popups.programming = "a" }
            compose
                .onNode(hasTestTag("Program auto"))
                .assertIsSelected()
                .assert(hasText("Claude Code"))
            compose.onNodeWithText("Close").performClick()
            write("\u001b[2J\u001b[HAllow this edit?\r\n❯ 1. Yes")
            until { chip() == title }
            // Under a shell, the same.
            report("bash")
            until { chip() == "bash  $title" }
            write(claude)
            until { chip() == "Claude Code  $title" }
            write("\u001b[2J\u001b[H$ ")
            until { chip() == "bash  $title" }
            // The keys leaving the pane, as it reconnects, take its screen's evidence; tmux has
            // said nothing new of it.
            write(claude)
            until { chip() == "Claude Code  $title" }
            fun screen() = compose.runOnUiThread {
                controller.programs.panes.value.evidence.getValue(pane).screen
            }
            compose.runOnUiThread {
                f.checkGate = CompletableDeferred()
                listener.onClosed(CloseReason.TRANSPORT_LOST)
            }
            until { controller.state.value is TerminalUiState.Reconnecting && screen() == null }
            compose.runOnUiThread { f.checkGate!!.complete(Unit) }
            until { controller.state.value is TerminalUiState.Live }
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun programListsThePluginsOfItsTilesController() {
        // Program… offers the plugins that its tile's panes choose among, which the app's graph
        // gives each controller (docs/program-plugins.md, "The contract").
        val f = SavedWorkspaceFixture(desktopCollection(), plugins = listOf(Codex))
        var view: DesktopView? = null
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(800, 600))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                f.owner.controller("a") != null
            }
            compose.runOnUiThread { view!!.popups.programming = "a" }
            compose.onNode(hasTestTag("Program codex")).assertExists()
            compose.onNode(hasTestTag("Program vim")).assertDoesNotExist()
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }
}
