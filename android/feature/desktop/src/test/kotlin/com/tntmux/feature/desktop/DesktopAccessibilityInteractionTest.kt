package com.tntmux.feature.desktop

import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.key
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.test.click
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.left
import androidx.compose.ui.test.top
import com.tntmux.core.model.key
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.testing.host
import com.tntmux.core.workspace.TerminalUiState
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class DesktopAccessibilityInteractionTest : DesktopComposeHostTest() {
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDesktopsAccessibilityTreeDescribesAndActsOnItsTilesAndTerminals() {
        // With TalkBack on, the desktop's virtual nodes describe the desktop and its actions, each
        // tile with its
        // chrome, the drawer that covers them, fullscreen's tile steps, and the grip's Match and
        // its notice.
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
        fun tree() = compose.runOnUiThread { view!!.accessibilityProvider.nodesForTesting }
        fun node(key: String) = tree().single { it.key == key }
        fun info(key: String) = compose.runOnUiThread {
            view!!.accessibilityProvider.let {
                it.createAccessibilityNodeInfo(it.idForTesting(key))!!
            }
        }
        fun perform(key: String, action: Int) = compose.runOnUiThread {
            view!!.accessibilityProvider.let {
                it.performAction(it.idForTesting(key), action, null)
            }
        }
        fun action(key: String, label: String) =
            info(key).actionList.single { it.label == label }.id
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
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            // The desktop and its actions; each tile, a focused, with its title bar, chip,
            // Fullscreen button, and grip.
            assertEquals("Virtual desktop", info(DESKTOP_NODE).contentDescription)
            // (a, focused and live, could take the keyboard: Show keyboard.)
            assertEquals(
                listOf("Open workspace menu", "Show keyboard"),
                node(DESKTOP_NODE).actions.map { it.first },
            )
            val title = node("title:a").description!!.removePrefix("Move ")
            info("tile:a").let {
                assertTrue(it.contentDescription!!.startsWith(title))
                assertTrue(it.isSelected)
            }
            assertFalse(info("tile:b").isSelected)
            info("chip:a").let {
                assertEquals("Tile menu for $title", it.contentDescription)
                assertTrue(it.isClickable)
                assertEquals("android.widget.Button", it.className)
            }
            assertEquals("Fullscreen $title", info("fullscreen:a").contentDescription)
            assertEquals("Resize $title", info("grip:a").contentDescription)
            assertTrue(info("grip:a").actionList.any { it.label == "Match other tmux client size" })
            // Only the focused tile has a grip; another tile's Focus tile focuses it, as a tap
            // does.
            assertTrue(tree().none { it.key == "grip:b" })
            assertTrue(info("tile:a").actionList.none { it.label == "Focus tile" })
            assertTrue(perform("tile:b", action("tile:b", "Focus tile")))
            compose.waitUntil(2_000) {
                frame()
                tree().any { it.key == "grip:b" }
            }
            assertTrue(info("tile:b").isSelected)
            assertTrue(tree().none { it.key == "grip:a" })
            assertTrue(perform("tile:a", action("tile:a", "Focus tile")))
            compose.waitUntil(2_000) {
                frame()
                tree().any { it.key == "grip:a" }
            }
            // Its terminal reads as live, and its focused pane as selected. A pane back in its
            // history has a Live
            // button.
            assertEquals("Live terminal", node("terminal:a").description)
            assertEquals(1, tree().count { it.key.startsWith("pane:a:") && it.selected })
            val pane = compose.runOnUiThread { view!!.tileHistoriesForTesting().keys.first() }
            compose.runOnUiThread {
                val engine =
                    f.owner
                        .controller("a")!!
                        .frame
                        .value!!
                        .panes
                        .first { it.snapshot.id == pane }
                        .engine
                engine.emulator.value!!.writeInput(
                    (1..100).joinToString("") { "\r\nline-$it" }.encodeToByteArray(),
                )
            }
            compose.waitUntil(3_000) {
                frame()
                compose.runOnUiThread {
                    view!!.tileHistoriesForTesting().getValue(pane).maxScrollback >= 50
                }
            }
            compose.runOnUiThread { view!!.tileHistoriesForTesting().getValue(pane).scrollBy(5) }
            fun liveButton() =
                tree().firstOrNull {
                    it.key.startsWith("button:a:") && it.description?.startsWith("Live ") == true
                }
            compose.waitUntil(3_000) {
                frame()
                liveButton() != null
            }
            val live = liveButton()!!
            assertEquals("pane:a:$pane", live.parent)
            assertTrue(
                tree().any { it.parent == "pane:a:$pane" && it.text == "History · 5 lines back" },
            )
            assertTrue(
                perform(live.key, android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK),
            )
            compose.waitUntil(3_000) {
                frame()
                compose.runOnUiThread {
                    view!!.tileHistoriesForTesting().getValue(pane).scrollbackPosition
                } == 0
            }
            // Its lines (termlib's overlay's): a command's prompt, input and output (OSC 133), each
            // line with its actions.
            compose.runOnUiThread {
                val engine =
                    f.owner
                        .controller("a")!!
                        .frame
                        .value!!
                        .panes
                        .first { it.snapshot.id == pane }
                        .engine
                engine.emulator.value!!.writeInput(
                    ("\r\n\u001b]133;A\u0007$ \u001b]133;B\u0007ls\r\n\u001b]133;C\u0007one\r\ntwo\r\n" +
                            "\u001b]133;D;0\u0007\u001b]133;A\u0007$ \u001b]133;B\u0007")
                        .encodeToByteArray(),
                )
            }
            // (Read as termlib's overlay reads them: prompts named. Since 0.3.14 a command's input
            // goes unnamed, as OSC 133's B
            // marks only where it starts.)
            fun line(text: (String) -> Boolean) =
                tree().lastOrNull { it.key.startsWith("line:a:$pane:") && text(it.text.orEmpty()) }
            // (The last prompt's line also says the command finished, with its exit code.)
            fun prompt() = line { "Command finished with exit code 0 Prompt: $" in it }
            compose.waitUntil(3_000) {
                frame()
                line { it.endsWith("Prompt: $  ls") } != null && prompt() != null
            }
            val ls = line { it.endsWith("Prompt: $  ls") }!!
            assertEquals(
                listOf(
                    "Copy Line",
                    "Read Last Output",
                    "Jump to Next Prompt",
                    "Jump to Previous Prompt",
                ),
                info(ls.key)
                    .actionList
                    .filter {
                        it.id !in
                            setOf(
                                android.view.accessibility.AccessibilityNodeInfo
                                    .ACTION_ACCESSIBILITY_FOCUS,
                                android.view.accessibility.AccessibilityNodeInfo
                                    .ACTION_CLEAR_ACCESSIBILITY_FOCUS,
                            )
                    }
                    .map { it.label },
            )
            // (termlib marks no command output, OSC 133's C: no line jumps to the next.)
            assertTrue(
                info(line { it == "one" }!!.key).actionList.none {
                    it.label == "Jump to Next Output"
                },
            )
            // Copy Line, and Read Last Output (the command's output).
            assertTrue(perform(ls.key, action(ls.key, "Copy Line")))
            compose.runOnUiThread {
                val clip =
                    activity
                        .get()
                        .getSystemService(android.content.ClipboardManager::class.java)
                        .primaryClip!!
                assertEquals("$ ls", clip.getItemAt(0).text.toString())
            }
            assertTrue(perform(ls.key, action(ls.key, "Read Last Output")))
            // A jump focuses the prompt it lands on; none past the last.
            val last = prompt()!!
            assertTrue(perform(last.key, action(last.key, "Jump to Previous Prompt")))
            compose.waitUntil(2_000) {
                frame()
                info(ls.key).isAccessibilityFocused
            }
            assertTrue(perform(ls.key, action(ls.key, "Jump to Next Prompt")))
            compose.waitUntil(2_000) {
                frame()
                info(last.key).isAccessibilityFocused
            }
            assertFalse(perform(last.key, action(last.key, "Jump to Next Prompt")))
            // A prompt gone into history: the jump moves the history to it, and its line takes the
            // focus.
            compose.runOnUiThread {
                val engine =
                    f.owner
                        .controller("a")!!
                        .frame
                        .value!!
                        .panes
                        .first { it.snapshot.id == pane }
                        .engine
                engine.emulator.value!!.writeInput(
                    ((1..40).joinToString("") { "\r\nfill-$it" } +
                            "\r\n\u001b]133;A\u0007% \u001b]133;B\u0007")
                        .encodeToByteArray(),
                )
            }
            compose.waitUntil(3_000) {
                frame()
                line { it.startsWith("Prompt: %") } != null
            }
            val newest = line { it.startsWith("Prompt: %") }!!
            assertTrue(perform(newest.key, action(newest.key, "Jump to Previous Prompt")))
            compose.waitUntil(2_000) {
                frame()
                tree().any {
                    it.key.startsWith("line:a:$pane:0:") &&
                        "Prompt: $" in it.text.orEmpty() &&
                        info(it.key).isAccessibilityFocused
                }
            }
            assertTrue(
                compose.runOnUiThread {
                    view!!.tileHistoriesForTesting().getValue(pane).scrollbackPosition
                } > 0,
            )
            compose.runOnUiThread {
                view!!.tileHistoriesForTesting().getValue(pane).scrollToBottom()
            }
            frame()
            // A pane with no finished command has no last output to read.
            tree()
                .first { it.key.startsWith("line:b:") }
                .let { assertFalse(perform(it.key, action(it.key, "Read Last Output"))) }
            // A line with a link (OSC 8) opens it as a tap on it does, its URL shown first.
            compose.runOnUiThread {
                val engine =
                    f.owner
                        .controller("a")!!
                        .frame
                        .value!!
                        .panes
                        .first { it.snapshot.id == pane }
                        .engine
                engine.emulator.value!!.writeInput(
                    "\r\n\u001b]8;;https://example.com/docs\u001b\\docs\u001b]8;;\u001b\\ here\r\n% "
                        .encodeToByteArray(),
                )
            }
            compose.waitUntil(3_000) {
                frame()
                line { "https://example.com/docs" in it } != null
            }
            val linked = line { "https://example.com/docs" in it }!!
            assertTrue(perform(linked.key, action(linked.key, "Open Link")))
            assertEquals("https://example.com/docs", compose.runOnUiThread { view!!.popups.link })
            compose.runOnUiThread { view!!.popups.link = null }
            // The focused pane's last lines, once they settle, a live region.
            compose.waitUntil(2_000) {
                idle(100)
                tree().any { it.key == "output:a:$pane" && it.text?.endsWith("%") == true }
            }
            // Without a screen reader (and with that setting off) its lines go.
            compose.runOnUiThread { shadowOf(manager).setTouchExplorationEnabled(false) }
            frame()
            assertTrue(tree().none { it.key.startsWith("line:") || it.key.startsWith("output:") })
            // With Settings' terminal text for every service, any service has them.
            compose.runOnUiThread {
                f.owner.settings.update { it.copy(terminalTextForAllAccessibility = true) }
            }
            compose.waitUntil(2_000) {
                frame()
                tree().any { it.key.startsWith("line:a:") }
            }
            compose.runOnUiThread {
                f.owner.settings.update { it.copy(terminalTextForAllAccessibility = false) }
                shadowOf(manager).setTouchExplorationEnabled(true)
            }
            frame()
            // With no service the tree goes; a service turning on builds it again.
            compose.runOnUiThread { shadowOf(manager).setEnabled(false) }
            frame()
            assertTrue(tree().isEmpty())
            compose.runOnUiThread { shadowOf(manager).setEnabled(true) }
            frame()
            assertEquals("Virtual desktop", node(DESKTOP_NODE).description)
            // Accessibility focus moves to a node and off it again.
            assertTrue(
                perform(
                    "chip:a",
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                ),
            )
            assertTrue(info("chip:a").isAccessibilityFocused)
            assertTrue(
                perform(
                    "chip:a",
                    android.view.accessibility.AccessibilityNodeInfo
                        .ACTION_CLEAR_ACCESSIBILITY_FOCUS,
                ),
            )
            assertFalse(info("chip:a").isAccessibilityFocused)
            // Touch exploration finds the chip.
            val chip = node("chip:a").bounds
            compose.runOnUiThread {
                val hover =
                    android.view.MotionEvent.obtain(
                        0L,
                        0L,
                        android.view.MotionEvent.ACTION_HOVER_MOVE,
                        chip.left + 4f,
                        chip.top + 4f,
                        0,
                    )
                hover.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                assertTrue(view!!.dispatchGenericMotionEvent(hover))
                hover.recycle()
            }
            // The chip's click opens its tile's menu.
            assertTrue(
                perform("chip:a", android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK),
            )
            frame()
            compose.runOnUiThread {
                assertEquals("a", view!!.popups.menu?.tileId)
                view!!.popups.menu = null
            }
            frame()
            // Open workspace menu opens the drawer, which then covers the desktop: no nodes.
            assertTrue(perform(DESKTOP_NODE, action(DESKTOP_NODE, "Open workspace menu")))
            frame()
            compose.runOnUiThread { assertTrue(view!!.popups.drawer.open) }
            assertTrue(tree().isEmpty())
            compose.waitForIdle()
            frame()
            compose.runOnUiThread {
                // The host's node has no desktop nodes then, but its real children: the drawer's
                // popups.
                assertTrue(
                    view!!
                        .accessibilityProvider
                        .createAccessibilityNodeInfo(android.view.View.NO_ID)!!
                        .childCount > 0,
                )
                // Touch exploration over the drawer goes to its Compose semantics.
                val hover =
                    android.view.MotionEvent.obtain(
                        0L,
                        0L,
                        android.view.MotionEvent.ACTION_HOVER_MOVE,
                        40f,
                        300f,
                        0,
                    )
                hover.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                assertTrue(view!!.dispatchGenericMotionEvent(hover))
                hover.recycle()
            }
            compose.runOnUiThread { view!!.popups.drawer.open = false }
            compose.waitForIdle()
            frame()
            // Match other tmux client size on the grip: its notice, a live region.
            assertTrue(perform("grip:a", action("grip:a", "Match other tmux client size")))
            compose.waitUntil(2_000) {
                frame()
                tree().any { it.key == "notice:a" }
            }
            assertTrue(
                info("notice:a").liveRegion == android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE,
            )
            // Fullscreen: the button restores, the title steps to the next tile, and there is no
            // grip.
            assertTrue(
                perform(
                    "fullscreen:a",
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK,
                ),
            )
            compose.waitUntil(2_000) {
                frame()
                f.owner.state.value.saved!!.fullscreenTileId == "a"
            }
            frame()
            assertEquals("Restore $title", node("fullscreen:a").description)
            assertEquals(listOf("Next tile"), node("title:a").actions.map { it.first })
            assertTrue(tree().none { it.key.startsWith("grip:") })
            assertTrue(perform("title:a", action("title:a", "Next tile")))
            compose.waitUntil(3_000) {
                frame()
                f.owner.state.value.saved!!.fullscreenTileId == "b"
            }
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun theDesktopsAccessibilityProviderKeepsItsNodesFocusAndHoverAndSendsOnlyWhileAServiceListens() {
        // The provider on a bare host. Ids last while their nodes do; focus and hover move between
        // nodes and off them;
        // clicks and custom actions act through the desktop; events go out only from an attached
        // host while a service listens.
        val manager =
            activity
                .get()
                .getSystemService(android.view.accessibility.AccessibilityManager::class.java)
        val acted = ArrayList<DesktopNodeAction>()
        compose.runOnUiThread {
            val host = android.widget.FrameLayout(activity.get())
            val provider =
                DesktopAccessibilityProvider(host) {
                    acted += it
                    it != DesktopNodeAction.Menu("b")
                }
            fun nodes(notice: String, b: Boolean = true) =
                listOfNotNull(
                    DesktopNode(
                        DESKTOP_NODE,
                        null,
                        PixelRect(0, 0, 400, 300),
                        description = "Virtual desktop",
                        actions = listOf("Open workspace menu" to DesktopNodeAction.OpenDrawer),
                    ),
                    DesktopNode(
                        "tile:a",
                        DESKTOP_NODE,
                        PixelRect(0, 0, 200, 200),
                        description = "a",
                        click = DesktopNodeAction.Menu("a"),
                    ),
                    DesktopNode(
                        "notice:a",
                        "tile:a",
                        PixelRect(10, 10, 50, 20),
                        text = notice,
                        live = true,
                    ),
                    DesktopNode(
                            "tile:b",
                            DESKTOP_NODE,
                            PixelRect(200, 0, 100, 100),
                            description = "b",
                            click = DesktopNodeAction.Menu("b"),
                            state = "Clipped",
                        )
                        .takeIf { b },
                )
            fun hover(action: Int, x: Float, y: Float) =
                android.view.MotionEvent.obtain(0L, 0L, action, x, y, 0).let { event ->
                    provider.hover(event, x, y).also { event.recycle() }
                }
            val focus = android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS
            val clear =
                android.view.accessibility.AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS
            val click = android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
            // No service listening: the tree is kept, nothing hovers and nothing is sent, even from
            // an unattached host.
            shadowOf(manager).setEnabled(false)
            provider.update(nodes("one"))
            assertFalse(provider.enabled)
            assertFalse(hover(android.view.MotionEvent.ACTION_HOVER_MOVE, 20f, 20f))
            val a = provider.idForTesting("tile:a")
            assertTrue(provider.performAction(a, focus, null))
            provider.announce("unattached")
            activity.get().setContentView(host)
            provider.announce("no service")
            shadowOf(manager).setEnabled(true)
            shadowOf(manager).setTouchExplorationEnabled(true)
            // The host's node: the desktop's node under it, with no real children.
            assertEquals(
                1,
                provider.createAccessibilityNodeInfo(android.view.View.NO_ID)!!.childCount,
            )
            // Focus: again on the same node does nothing; moving it and clearing only the focused
            // node.
            assertFalse(provider.performAction(a, focus, null))
            val desktop = provider.idForTesting(DESKTOP_NODE)
            assertFalse(provider.performAction(desktop, clear, null))
            assertTrue(provider.performAction(desktop, focus, null))
            assertFalse(provider.createAccessibilityNodeInfo(a)!!.isAccessibilityFocused)
            // (The window drops every focus on a virtual node's clear: the new one's focus outlasts
            // the old one's clearing.)
            assertTrue(provider.createAccessibilityNodeInfo(desktop)!!.isAccessibilityFocused)
            assertTrue(provider.performAction(a, focus, null))
            assertTrue(provider.createAccessibilityNodeInfo(a)!!.isAccessibilityFocused)
            assertTrue(provider.performAction(desktop, focus, null))
            // Hover: the deepest node under the finger, the same one again, off every node, and the
            // hover's end.
            assertTrue(hover(android.view.MotionEvent.ACTION_HOVER_ENTER, 20f, 20f))
            assertTrue(hover(android.view.MotionEvent.ACTION_HOVER_MOVE, 22f, 22f))
            assertFalse(hover(android.view.MotionEvent.ACTION_HOVER_MOVE, 350f, 350f))
            assertTrue(hover(android.view.MotionEvent.ACTION_HOVER_MOVE, 250f, 20f))
            assertFalse(hover(android.view.MotionEvent.ACTION_HOVER_EXIT, 250f, 20f))
            assertTrue(hover(android.view.MotionEvent.ACTION_HOVER_MOVE, 250f, 20f))
            // Clicks act through the desktop (b's is refused); an action past the node's own does
            // nothing; unknown ids nothing.
            val b = provider.idForTesting("tile:b")
            assertTrue(provider.performAction(a, click, null))
            assertFalse(provider.performAction(b, click, null))
            assertFalse(provider.performAction(provider.idForTesting("notice:a"), click, null))
            assertTrue(
                provider.performAction(
                    desktop,
                    R.id.desktop_action_open_drawer,
                    null,
                ),
            )
            assertFalse(
                provider.performAction(
                    desktop,
                    R.id.desktop_action_show_keyboard,
                    null,
                ),
            )
            assertEquals(
                listOf(
                    DesktopNodeAction.Menu("a"),
                    DesktopNodeAction.Menu("b"),
                    DesktopNodeAction.OpenDrawer,
                ),
                acted,
            )
            assertNull(provider.createAccessibilityNodeInfo(9_999))
            assertFalse(provider.focus("tile:z"))
            // Focusing the focused node again reads it again: it keeps the focus.
            assertTrue(provider.focus("tile:a"))
            assertTrue(provider.focus("tile:a"))
            assertTrue(provider.createAccessibilityNodeInfo(a)!!.isAccessibilityFocused)
            provider.announce("said")
            assertFalse(provider.performAction(9_999, click, null))
            provider.performAction(android.view.View.NO_ID, focus, null)
            // A TalkBack menu keeps working as controls appear or their translations change.
            fun stepIds(vararg labels: String) =
                provider
                    .createAccessibilityNodeInfo(desktop)!!
                    .actionList
                    .filter { it.label in labels }
                    .associate { it.label.toString() to it.id }
            val menu = stepIds("Open workspace menu").getValue("Open workspace menu")
            provider.update(
                nodes("one").map {
                    if (it.key == DESKTOP_NODE)
                        it.copy(
                            actions =
                                listOf(
                                    "Show keyboard" to DesktopNodeAction.ShowKeyboard,
                                ) + it.actions,
                        )
                    else it
                },
            )
            assertEquals(menu, stepIds("Open workspace menu").getValue("Open workspace menu"))
            assertTrue(provider.performAction(desktop, menu, null))
            assertEquals(DesktopNodeAction.OpenDrawer, acted.last())
            val keyboard = stepIds("Show keyboard").getValue("Show keyboard")
            provider.update(
                nodes("one").map { node ->
                    if (node.key == DESKTOP_NODE)
                        node.copy(
                            actions =
                                listOf(
                                    "Ouvrir" to DesktopNodeAction.ShowKeyboard,
                                    "Ouvrir" to DesktopNodeAction.OpenDrawer,
                                ),
                        )
                    else node
                },
            )
            assertEquals(
                setOf(menu, keyboard),
                provider
                    .createAccessibilityNodeInfo(desktop)!!
                    .actionList
                    .filter { it.label == "Ouvrir" }
                    .map { it.id }
                    .toSet(),
            )
            assertTrue(provider.performAction(desktop, menu, null))
            assertEquals(DesktopNodeAction.OpenDrawer, acted.last())
            assertTrue(provider.performAction(desktop, keyboard, null))
            assertEquals(DesktopNodeAction.ShowKeyboard, acted.last())
            provider.endHover()
            provider.endHover()
            assertTrue(hover(android.view.MotionEvent.ACTION_HOVER_MOVE, 250f, 20f))
            // A node's id lasts while it does; b's goes with it, and with it its hover; the
            // notice's new text is announced.
            assertEquals("Clipped", provider.createAccessibilityNodeInfo(b)!!.stateDescription)
            fun uniqueId(id: Int) =
                androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(
                        provider.createAccessibilityNodeInfo(id)!!,
                    )
                    .uniqueId
            assertEquals("tile:a", uniqueId(a))
            assertEquals("tile:b", uniqueId(b))
            provider.update(nodes("one"))
            provider.update(nodes("two", b = false))
            assertEquals(a, provider.idForTesting("tile:a"))
            assertEquals("tile:a", uniqueId(a))
            assertNull(provider.createAccessibilityNodeInfo(b))
            assertEquals(
                "two",
                provider
                    .createAccessibilityNodeInfo(provider.idForTesting("notice:a"))!!
                    .text
                    .toString(),
            )
            assertTrue(provider.createAccessibilityNodeInfo(a)!!.isAccessibilityFocused)
            provider.update(emptyList())
            assertNull(provider.createAccessibilityNodeInfo(desktop))
            activity.get().setContentView(android.view.View(activity.get()))
        }
    }
}
