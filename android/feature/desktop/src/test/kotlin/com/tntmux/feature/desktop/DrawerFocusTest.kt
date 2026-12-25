package com.tntmux.feature.desktop

import androidx.compose.ui.graphics.vector.ImageVector
import com.tntmux.core.testing.navigationCollection
import com.tntmux.core.ui.DrawerIcons
import com.tntmux.core.workspace.NavigationRequest
import com.tntmux.core.workspace.PaneEditMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The drawer's focused-tile section: what the focused tile can do, and why not when it can't. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class DrawerFocusTest {
    private val testResources
        get() = RuntimeEnvironment.getApplication().resources

    private val done = mutableListOf<String>()
    private val host =
        object : DesktopDrawerHost {
            override fun toggleKeyboard() {
                done += "keyboard"
            }

            override fun navigate(request: NavigationRequest) {
                done += "navigate"
            }

            override fun locate(tileId: String) {
                done += "locate $tileId"
            }

            override val resizePanes: () -> Unit = { done += "resize" }
            override val rearrangePanes: () -> Unit = { done += "rearrange" }
            override val endPaneEdit: () -> Unit = { done += "end" }
        }
    private val saved = navigationCollection().copy(focusedTileId = "a")
    private val live =
        DrawerModel(
            editable = true,
            keyboardAvailable = true,
            locate = "a",
            labels = mapOf("a" to "Editor"),
            hosts = mapOf("a" to "Build box"),
            canResize = true,
            canRearrange = true,
            focusLive = true,
            focusPanes = 1,
        )

    private fun rows(model: DrawerModel) =
        testResources.drawerFocus(saved, model, host) { done += "clear" }!!.actions

    private fun DrawerAction.shown() = Triple(label, enabled, detail)

    @Test
    fun nothingFocusedOffersNoTile() {
        assertNull(testResources.drawerFocus(saved.copy(focusedTileId = null), live, host) {})
    }

    @Test
    fun aLiveTileWithOnePaneOffersLocateTheKeyboardAndClearFocus() {
        val focus = testResources.drawerFocus(saved, live, host) { done += "clear" }!!
        assertEquals("Editor", focus.title)
        assertEquals("the host's friendly name, as its chip has it", "Build box", focus.host)
        assertEquals(
            listOf(
                Triple("Locate", true, null),
                Triple("Show keyboard", true, null),
                Triple("Clear focus", true, null),
            ),
            focus.actions.map { it.shown() },
        )
        assertEquals(
            listOf(DrawerIcons.Locate, DrawerIcons.Keyboard, DrawerIcons.ClearFocus),
            focus.actions.map { it.icon },
        )
        assertEquals("Locate focused window", focus.actions[0].description)
        focus.actions.forEach { it.onClick() }
        assertEquals(listOf("locate a", "keyboard", "clear"), done)
    }

    @Test
    fun aTileWithoutALabelIsNamedByItsHostOnce() {
        // A title that is the host's has no host line (as a chip has none); one not yet named falls
        // back to the saved host.
        assertEquals(
            "Build box" to "",
            testResources
                .drawerFocus(saved, live.copy(labels = mapOf("a" to "Build box")), host) {}!!
                .let {
                    it.title to it.host
                },
        )
        assertEquals(
            "Build box",
            testResources
                .drawerFocus(saved, live.copy(labels = mapOf("a" to " ")), host) {}!!
                .title,
        )
        assertEquals(
            "Build box" to "",
            testResources
                .drawerFocus(saved, live.copy(labels = emptyMap()), host) {}!!
                .let {
                    it.title to it.host
                },
        )
        assertEquals(
            "",
            testResources
                .drawerFocus(saved, live.copy(labels = emptyMap(), hosts = emptyMap()), host) {}!!
                .host,
        )
        assertEquals(
            "Saved host",
            testResources
                .drawerFocus(saved, live.copy(labels = emptyMap(), hosts = emptyMap()), host) {}!!
                .title,
        )
    }

    @Test
    fun paneEditsShowOnlyWithPanesToEditAndHideKeyboardWhileRequested() {
        assertTrue(rows(live).none { it.label == "Resize panes" || it.label == "Rearrange panes" })
        assertEquals(
            listOf("Locate", "Show keyboard", "Resize panes", "Rearrange panes", "Clear focus"),
            rows(live.copy(focusPanes = 2)).map { it.label },
        )
        assertEquals(
            "Hide keyboard",
            rows(live.copy(keyboardRequested = true, keyboardAvailable = false))[1].label,
        )
        assertTrue(rows(live.copy(keyboardRequested = true, keyboardAvailable = false))[1].enabled)
        rows(live.copy(focusPanes = 2))
            .filter { it.label.endsWith("panes") }
            .forEach { it.onClick() }
        assertEquals(listOf("resize", "rearrange"), done)
    }

    @Test
    fun whatATileCantDoSaysWhy() {
        // Not connected: no keyboard, no pane edits, each saying so.
        val offline =
            rows(
                live.copy(
                    keyboardAvailable = false,
                    canResize = false,
                    canRearrange = false,
                    focusLive = false,
                    focusPanes = 2,
                ),
            )
        assertEquals(
            listOf(
                Triple("Locate", true, null),
                Triple("Show keyboard", false, "Not connected"),
                Triple("Resize panes", false, "Not connected"),
                Triple("Rearrange panes", false, "Not connected"),
                Triple("Clear focus", true, null),
            ),
            offline.map { it.shown() },
        )
        // Resizing: it ends there, and the rest waits for it.
        val resizing =
            rows(
                live.copy(
                    keyboardAvailable = false,
                    canRearrange = false,
                    paneMode = PaneEditMode.RESIZE,
                    focusPanes = 2,
                ),
            )
        assertEquals(
            listOf(
                Triple("Locate", true, null),
                Triple("Show keyboard", false, "Finish the pane edit first"),
                Triple("Done resizing", true, null),
                Triple("Rearrange panes", false, "Finish the pane edit first"),
                Triple("Clear focus", true, null),
            ),
            resizing.map { it.shown() },
        )
        assertEquals(
            "Done rearranging",
            rows(live.copy(paneMode = PaneEditMode.REARRANGE))[3].label,
        )
        // A passing reason (a window switching, a save in flight) has no line: the action is only
        // unavailable for now.
        assertEquals(
            Triple("Resize panes", false, null),
            rows(live.copy(canResize = false, focusPanes = 2))[2].shown(),
        )
    }

    @Test
    fun fullscreenHasNoLocateAndAnExitHasNothingToEdit() {
        assertEquals(
            listOf("Show keyboard", "Clear focus"),
            rows(live.copy(locate = null)).map { it.label },
        )
        // While exiting nothing is editable: `Locate` and `Clear focus` wait.
        assertEquals(
            listOf(false, false),
            rows(live.copy(editable = false))
                .filter { it.label in listOf("Locate", "Clear focus") }
                .map { it.enabled },
        )
        // Locate also waits for a navigation in flight.
        assertEquals(
            false,
            rows(live.copy(navigation = false)).first { it.label == "Locate" }.enabled,
        )
    }

    @Test
    fun stepsActOnlyWhileEditableAndNoNavigationIsSaving() {
        assertTrue(DrawerModel(editable = true).steps)
        assertFalse("exiting", DrawerModel(editable = false).steps)
        assertFalse("a navigation saving", DrawerModel(editable = true, navigation = false).steps)
    }

    @Test
    fun everyIconIsALineDrawingOnTheMaterialGrid() {
        val icons = drawerIcons()
        assertTrue(
            "found by their getters",
            icons.containsAll(listOf(DrawerIcons.Add, DrawerIcons.Hide)),
        )
        for (icon in icons) {
            assertEquals(icon.name, 24f, icon.viewportWidth)
            assertEquals(icon.name, 24f, icon.viewportHeight)
            assertTrue(icon.name, icon.root.size > 0)
        }
        assertEquals("one icon each", icons.size, icons.map { it.name }.toSet().size)
    }
}

/** Every icon [DrawerIcons] declares, by its getters, so a new one can't be left out. */
internal fun drawerIcons(): List<ImageVector> =
    DrawerIcons::class
        .java
        .methods
        .filter { it.parameterCount == 0 && it.returnType == ImageVector::class.java }
        .sortedBy { it.name }
        .map { it.invoke(DrawerIcons) as ImageVector }
