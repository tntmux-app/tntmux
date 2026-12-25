package com.tntmux.feature.settings

import android.os.Looper
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.scale
import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SavedKeyBinding
import com.tntmux.core.input.SavedMacro
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedFrameRates
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.testing.WorkspaceComposeHostTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class WorkspacePreferencesTest : WorkspaceComposeHostTest() {
    @Test
    fun resizePreferenceAcknowledgesOneWriteAndRetainsItsValueOnFailureWithoutChangingTiles() {
        val f = workspaceFixture(desktopCollection(), presented = true)
        try {
            onMain { f.owner.foregroundEntry() }
            content {
                MaterialTheme { WorkspaceSettingsScreen(f.owner.settings, {}, {}, {}, {}, {}) }
            }
            val setting = compose.onNodeWithText("Scale content when resizing tiles")
            setting.assertIsOff()
            val tiles = f.repo.saved.tiles
            compose.runOnIdle {
                f.preferencesRepo.gateOnWrite = f.preferencesRepo.writes + 1
                f.preferencesRepo.writeGate = CompletableDeferred()
            }
            setting.performScrollTo().performClick()
            setting.assertIsNotEnabled()
            compose.runOnIdle {
                assertFalse(f.preferencesRepo.saved.scaleTilesOnResize)
                assertEquals(tiles, f.repo.saved.tiles)
                f.preferencesRepo.writeGate!!.complete(Unit)
            }
            setting.assertIsOn().assertIsEnabled()
            compose.runOnIdle {
                f.preferencesRepo.writeFailure = java.io.IOException("Preference disk full")
            }
            setting.performClick()
            setting.assertIsOn().assertIsEnabled()
            compose.onNodeWithText("Preference disk full").assertIsDisplayed()
            compose.runOnIdle { f.preferencesRepo.writeFailure = null }
            setting.performClick()
            setting.assertIsOff().assertIsEnabled()
            compose.runOnIdle {
                assertEquals(tiles, f.repo.saved.tiles)
                assertEquals(listOf(1, 1), f.windowSizeRequestCounts())
            }
            compose.runOnIdle {
                f.repo.gateOnWrite = f.repo.writes + 1
                f.repo.writeGate = CompletableDeferred()
                f.owner.exit()
            }
            setting.assertIsNotEnabled()
        } finally {
            compose.runOnIdle {
                f.repo.writeGate?.complete(Unit)
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun outputFrameCapIsAnAcknowledgedPreference() {
        val f = workspaceFixture(desktopCollection().copy(autoResume = false))
        try {
            onMain { f.owner.foregroundEntry(deliberate = false) }
            content {
                MaterialTheme { WorkspaceSettingsScreen(f.owner.settings, {}, {}, {}, {}, {}) }
            }
            val cap = compose.onNodeWithText("Limit terminal output to 30 fps")
            val scale = compose.onNodeWithText("Scale content when resizing tiles")
            cap.performScrollTo().assertIsOff()
            cap.assertIsDisplayed()
            val tiles = f.repo.saved.tiles
            compose.runOnIdle {
                f.preferencesRepo.gateOnWrite = f.preferencesRepo.writes + 1
                f.preferencesRepo.writeGate = CompletableDeferred()
            }
            cap.performClick()
            // One write at a time: both switches wait for the acknowledgement.
            cap.assertIsNotEnabled()
            scale.assertIsNotEnabled()
            compose.runOnIdle {
                assertFalse(f.preferencesRepo.saved.limitOutputFrameRate)
                f.preferencesRepo.writeGate!!.complete(Unit)
            }
            cap.assertIsOn().assertIsEnabled()
            scale.assertIsOff().assertIsEnabled()
            compose.runOnIdle {
                assertTrue(f.preferencesRepo.saved.limitOutputFrameRate)
                assertFalse(f.preferencesRepo.saved.scaleTilesOnResize)
                assertEquals(tiles, f.repo.saved.tiles)
                f.preferencesRepo.writeFailure = java.io.IOException("Preference disk full")
            }
            cap.performClick()
            cap.assertIsOn().assertIsEnabled()
            compose.onNodeWithText("Preference disk full").assertIsDisplayed()
            compose.runOnIdle { f.preferencesRepo.writeFailure = null }
            // An Exit while a change saves leaves it unacknowledged, whatever its write did, since
            // Exit owns the workspace now.
            compose.runOnIdle {
                f.preferencesRepo.gateOnWrite = f.preferencesRepo.writes + 1
                f.preferencesRepo.writeGate = CompletableDeferred()
            }
            val change = compose.runOnIdle {
                f.owner.settings.update { it.copy(limitOutputFrameRate = false) }
            }
            compose.runOnIdle {
                f.owner.exit()
                f.preferencesRepo.writeGate!!.complete(Unit)
            }
            compose.waitUntil(2_000) {
                shadowOf(Looper.getMainLooper()).idle()
                change.isCompleted
            }
            compose.runOnIdle { assertFalse(runBlocking { change.await() }) }
        } finally {
            compose.runOnIdle {
                f.preferencesRepo.writeGate?.complete(Unit)
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun terminalTextForAllAccessibilityIsAnAcknowledgedPreference() {
        val f = workspaceFixture(desktopCollection().copy(autoResume = false))
        try {
            onMain { f.owner.foregroundEntry(deliberate = false) }
            content {
                MaterialTheme { WorkspaceSettingsScreen(f.owner.settings, {}, {}, {}, {}, {}) }
            }
            val all = compose.onNodeWithText("Terminal text for all accessibility services")
            all.performScrollTo().assertIsOff()
            compose.runOnIdle {
                f.preferencesRepo.gateOnWrite = f.preferencesRepo.writes + 1
                f.preferencesRepo.writeGate = CompletableDeferred()
            }
            all.performClick()
            all.assertIsNotEnabled()
            compose.runOnIdle {
                assertFalse(f.preferencesRepo.saved.terminalTextForAllAccessibility)
                f.preferencesRepo.writeGate!!.complete(Unit)
            }
            all.assertIsOn().assertIsEnabled()
            compose.runOnIdle {
                assertTrue(f.preferencesRepo.saved.terminalTextForAllAccessibility)
                assertFalse(f.preferencesRepo.saved.limitOutputFrameRate)
            }
        } finally {
            compose.runOnIdle {
                f.preferencesRepo.writeGate?.complete(Unit)
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun developerSettingsTuneTheWatchedTileRule() {
        // Tile a's left edge is 30 dp off screen, past three columns; b is wholly in view.
        val f =
            workspaceFixture(
                desktopCollection()
                    .copy(
                        focusedTileId = null,
                        viewport = DesktopViewport(30f, 0f, 1f),
                    ),
            )
        try {
            content {
                MaterialTheme { WorkspaceSettingsScreen(f.owner.settings, {}, {}, {}, {}, {}) }
            }
            fun node(description: String) =
                compose.onNodeWithContentDescription(description).performScrollTo()
            fun switchNode(title: String) = compose.onNodeWithText(title).performScrollTo()
            fun update(rates: SavedFrameRates) = compose.runOnIdle {
                runBlocking {
                    assertTrue(f.owner.settings.update { it.copy(tileFrameRates = rates) }.await())
                }
            }
            // Before the workspace loads: the decided defaults, waiting.
            switchNode("Slow tiles nobody watches").assertIsOn().assertIsNotEnabled()
            switchNode("Show frame-rate classes").assertIsOff().assertIsNotEnabled()
            node("Raise Slowed rate").assertIsNotEnabled()
            compose.runOnIdle { f.owner.foregroundEntry(deliberate = false) }
            switchNode("Slow tiles nobody watches").assertIsOn().assertIsEnabled()
            node("Left edge allowance: 3 columns").assertExists()
            node("Visible area: 20%").assertExists()
            node("Slowed rate: 10 fps").assertExists()
            switchNode("Show frame-rate classes").assertIsOff()
            // One write at a time: every control waits for the acknowledgement.
            compose.runOnIdle {
                f.preferencesRepo.gateOnWrite = f.preferencesRepo.writes + 1
                f.preferencesRepo.writeGate = CompletableDeferred()
            }
            node("Raise Left edge allowance").performClick()
            for (control in
                listOf(
                    "Lower Left edge allowance",
                    "Raise Left edge allowance",
                    "Lower Visible area",
                    "Raise Visible area",
                    "Lower Slowed rate",
                    "Raise Slowed rate",
                )) {
                node(control).assertIsNotEnabled()
            }
            switchNode("Slow tiles nobody watches").assertIsNotEnabled()
            switchNode("Show frame-rate classes").assertIsNotEnabled()
            compose.runOnIdle {
                assertEquals(SavedFrameRates(), f.preferencesRepo.saved.tileFrameRates)
                f.preferencesRepo.writeGate!!.complete(Unit)
            }
            node("Left edge allowance: 4 columns").assertExists()
            node("Raise Left edge allowance").assertIsEnabled()
            node("Lower Visible area").performClick()
            compose.waitUntil(2_000) {
                f.preferencesRepo.saved.tileFrameRates.minVisibleAreaPercent == 15
            }
            node("Lower Left edge allowance").performClick()
            compose.waitUntil(2_000) { f.preferencesRepo.saved.tileFrameRates.leftSlopColumns == 3 }
            node("Raise Visible area").performClick()
            compose.waitUntil(2_000) {
                f.preferencesRepo.saved.tileFrameRates.minVisibleAreaPercent == 20
            }
            node("Raise Slowed rate").performClick()
            compose.waitUntil(2_000) { f.preferencesRepo.saved.tileFrameRates.reducedFps == 15 }
            node("Lower Slowed rate").performClick()
            compose.waitUntil(2_000) { f.preferencesRepo.saved.tileFrameRates.reducedFps == 10 }
            // A rate between the steps moves to the next one either way.
            update(SavedFrameRates(reducedFps = 7))
            node("Lower Slowed rate").performClick()
            compose.waitUntil(2_000) { f.preferencesRepo.saved.tileFrameRates.reducedFps == 5 }
            update(SavedFrameRates(reducedFps = 7))
            node("Raise Slowed rate").performClick()
            compose.waitUntil(2_000) { f.preferencesRepo.saved.tileFrameRates.reducedFps == 10 }
            // At a bound, the step that would leave the range is off.
            update(SavedFrameRates(true, 0, 100, 1))
            node("Lower Left edge allowance").assertIsNotEnabled()
            node("Raise Visible area").assertIsNotEnabled()
            node("Lower Slowed rate").assertIsNotEnabled()
            update(SavedFrameRates(true, 20, 0, 30))
            node("Raise Left edge allowance").assertIsNotEnabled()
            node("Lower Visible area").assertIsNotEnabled()
            node("Raise Slowed rate").assertIsNotEnabled()
            // Off, its parameters wait.
            switchNode("Slow tiles nobody watches").performClick()
            compose.waitUntil(2_000) { !f.preferencesRepo.saved.tileFrameRates.enabled }
            node("Raise Visible area").assertIsNotEnabled()
            switchNode("Slow tiles nobody watches").performClick()
            compose.waitUntil(2_000) { f.preferencesRepo.saved.tileFrameRates.enabled }
            update(SavedFrameRates())
            switchNode("Show frame-rate classes").performClick()
            compose.waitUntil(2_000) { f.preferencesRepo.saved.showFrameRateClasses }

            // Window sizing: switch modes and step adaptive thresholds.
            node("Always pinned").performClick()
            compose.waitUntil(2_000) {
                f.preferencesRepo.saved.windowSizing.mode ==
                    com.tntmux.core.model.WindowSizingMode.ALWAYS_PINNED
            }
            node("Focus only").performClick()
            compose.waitUntil(2_000) {
                f.preferencesRepo.saved.windowSizing.mode ==
                    com.tntmux.core.model.WindowSizingMode.FOCUS_ONLY
            }
            node("Adaptive").performClick()
            compose.waitUntil(2_000) {
                f.preferencesRepo.saved.windowSizing.mode ==
                    com.tntmux.core.model.WindowSizingMode.ADAPTIVE
            }
            node("Raise Pin screen share").performClick()
            compose.waitUntil(2_000) {
                f.preferencesRepo.saved.windowSizing.minViewportAreaPercent == 55
            }
            node("Lower Pin screen share").performClick()
            compose.waitUntil(2_000) {
                f.preferencesRepo.saved.windowSizing.minViewportAreaPercent == 50
            }
            node("Lower Off-screen release").performClick()
            compose.waitUntil(2_000) {
                f.preferencesRepo.saved.windowSizing.offscreenReleaseSeconds == 60
            }
            node("Raise Off-screen release").performClick()
            compose.waitUntil(2_000) {
                f.preferencesRepo.saved.windowSizing.offscreenReleaseSeconds == 120
            }
            compose.runOnIdle {
                runBlocking {
                    assertTrue(
                        f.owner.settings
                            .update {
                                it.copy(
                                    windowSizing =
                                        com.tntmux.core.model.SavedWindowSizing(
                                            offscreenReleaseSeconds = 0,
                                        ),
                                )
                            }
                            .await(),
                    )
                }
            }
            node("Off-screen release: Immediate").assertExists()
            node("Lower Off-screen release").assertIsNotEnabled()
            // Upper and lower bounds turn off their respective step buttons.
            compose.runOnIdle {
                runBlocking {
                    assertTrue(
                        f.owner.settings
                            .update {
                                it.copy(
                                    windowSizing =
                                        com.tntmux.core.model.SavedWindowSizing(
                                            minViewportAreaPercent = 10,
                                            offscreenReleaseSeconds = 600,
                                        ),
                                )
                            }
                            .await(),
                    )
                }
            }
            node("Lower Pin screen share").assertIsNotEnabled()
            node("Raise Off-screen release").assertIsNotEnabled()
            compose.runOnIdle {
                runBlocking {
                    assertTrue(
                        f.owner.settings
                            .update {
                                it.copy(
                                    windowSizing =
                                        com.tntmux.core.model.SavedWindowSizing(
                                            minViewportAreaPercent = 100,
                                        ),
                                )
                            }
                            .await(),
                    )
                }
            }
            node("Raise Pin screen share").assertIsNotEnabled()
        } finally {
            compose.runOnIdle {
                f.preferencesRepo.writeGate?.complete(Unit)
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun resizePreferenceRebindsToReplacementOwnerWithoutChangingThePreviousCollection() {
        val first = workspaceFixture(desktopCollection().copy(autoResume = false))
        val second =
            workspaceFixture(
                desktopCollection().copy(autoResume = false),
                preferences = SavedPreferences(scaleTilesOnResize = true),
            )
        val selected = mutableStateOf(first.owner)
        try {
            onMain {
                first.owner.foregroundEntry(deliberate = false)
                second.owner.foregroundEntry(deliberate = false)
            }
            content {
                MaterialTheme {
                    WorkspaceSettingsScreen(selected.value.settings, {}, {}, {}, {}, {})
                }
            }
            val setting = compose.onNodeWithText("Scale content when resizing tiles")
            setting.assertIsOff().performClick()
            setting.assertIsOn()
            compose.runOnIdle { selected.value = second.owner }
            setting.assertIsOn().performClick()
            setting.assertIsOff()
            compose.runOnIdle {
                assertTrue(first.preferencesRepo.saved.scaleTilesOnResize)
                assertFalse(second.preferencesRepo.saved.scaleTilesOnResize)
                assertEquals(0, first.connectionOpenCount)
                assertEquals(0, second.connectionOpenCount)
                selected.value = first.owner
            }
            setting.assertIsOn()
            compose.runOnIdle {
                assertEquals(desktopCollection().tiles, first.repo.saved.tiles)
                assertEquals(first.repo.saved.tiles, second.repo.saved.tiles)
            }
        } finally {
            compose.runOnIdle {
                activity.get().setContent {}
                first.close()
                second.close()
            }
        }
    }

    @Test
    fun wholePixelRowsIsAnAcknowledgedPreferenceTheDesktopGivesItsTerminals() {
        val f = workspaceFixture(desktopCollection().copy(autoResume = false))
        try {
            onMain { f.owner.foregroundEntry(deliberate = false) }
            content {
                MaterialTheme { WorkspaceSettingsScreen(f.owner.settings, {}, {}, {}, {}, {}) }
            }
            val whole = compose.onNodeWithText("Whole-pixel rows")
            val scale = compose.onNodeWithText("Scale content when resizing tiles")
            whole.performScrollTo().assertIsOff()
            compose.runOnIdle {
                f.preferencesRepo.gateOnWrite = f.preferencesRepo.writes + 1
                f.preferencesRepo.writeGate = CompletableDeferred()
            }
            whole.performClick()
            // One write at a time: both switches wait for the acknowledgement.
            whole.assertIsNotEnabled()
            scale.assertIsNotEnabled()
            compose.runOnIdle {
                assertFalse(f.preferencesRepo.saved.wholePixelRows)
                f.preferencesRepo.writeGate!!.complete(Unit)
            }
            whole.assertIsOn().assertIsEnabled()
            compose.runOnIdle {
                assertTrue(f.preferencesRepo.saved.wholePixelRows)
                assertFalse(f.preferencesRepo.saved.scaleTilesOnResize)
                assertEquals(desktopCollection().tiles, f.repo.saved.tiles)
            }
            whole.performClick()
            whole.assertIsOff().assertIsEnabled()
            compose.runOnIdle { assertFalse(f.preferencesRepo.saved.wholePixelRows) }
            // Snap tiles when moving is on by default and toggles with acknowledged saves.
            val snap = compose.onNodeWithText("Snap tiles when moving")
            snap.performScrollTo().assertIsOn().performClick()
            compose.waitUntil(2_000) { !f.preferencesRepo.saved.snapTilesOnMove }
            snap.assertIsOff().performClick()
            compose.waitUntil(2_000) { f.preferencesRepo.saved.snapTilesOnMove }
            snap.assertIsOn()
            // So is the extra keys' row while the keyboard is hidden (on by default; these fixtures
            // turn it off).
            val keys = compose.onNodeWithText("Keys while the keyboard is hidden")
            keys.performScrollTo().assertIsOff().performClick()
            compose.waitUntil(2_000) { f.preferencesRepo.saved.keysWithoutKeyboard }
            val editButton = compose.onNodeWithText("Show edit button on extra keys")
            editButton.performScrollTo().assertIsOn().performClick()
            compose.waitUntil(2_000) { !f.preferencesRepo.saved.showExtraKeysEditButton }
            editButton.assertIsOff().performClick()
            compose.waitUntil(2_000) { f.preferencesRepo.saved.showExtraKeysEditButton }
            editButton.assertIsOn()
            // So are keyboard suggestions (off by default).
            compose
                .onNodeWithText("Keyboard suggestions")
                .performScrollTo()
                .assertIsOff()
                .performClick()
            compose.waitUntil(2_000) { f.preferencesRepo.saved.keyboardSuggestions }
            // And recognizing programs, which waits for its write as they do. It's on by default
            // (docs/program-plugins.md, "Detection, overrides, and the title bar").
            val programs = compose.onNodeWithText("Recognize programs")
            compose.runOnIdle {
                f.preferencesRepo.gateOnWrite = f.preferencesRepo.writes + 1
                f.preferencesRepo.writeGate = CompletableDeferred()
            }
            programs.performScrollTo().assertIsOn().performClick()
            programs.assertIsNotEnabled()
            compose.runOnIdle {
                assertTrue(f.preferencesRepo.saved.recognizePrograms)
                f.preferencesRepo.writeGate!!.complete(Unit)
            }
            programs.assertIsOff().assertIsEnabled()
            compose.runOnIdle { assertFalse(f.preferencesRepo.saved.recognizePrograms) }
            // Neither can change while an exit is under way.
            compose.runOnIdle {
                f.repo.gateOnWrite = f.repo.writes + 1
                f.repo.writeGate = CompletableDeferred()
                f.owner.exit()
            }
            compose.waitUntil(2_000) { f.owner.state.value.exiting }
            keys.assertIsOn().assertIsNotEnabled()
            compose.onNodeWithText("Keyboard suggestions").assertIsOn().assertIsNotEnabled()
            compose.onNodeWithText("Recognize programs").assertIsOff().assertIsNotEnabled()
        } finally {
            compose.runOnIdle {
                f.repo.writeGate?.complete(Unit)
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun resizePreferenceStaysDisabledWhileTheWorkspaceLoads() {
        val fixture = workspaceFixture(desktopCollection())
        val load = CompletableDeferred<Unit>()
        try {
            onMain {
                fixture.repo.loadGate = load
                fixture.owner.foregroundEntry()
            }
            content {
                MaterialTheme {
                    WorkspaceSettingsScreen(fixture.owner.settings, {}, {}, {}, {}, {})
                }
            }
            compose
                .onNodeWithText("Scale content when resizing tiles")
                .assertIsOff()
                .assertIsNotEnabled()
        } finally {
            onMain {
                load.complete(Unit)
                fixture.close()
            }
        }
    }

    @Test
    fun settingsSummarizeTheShortcuts() {
        val resources = activity.get().resources
        assertEquals("None. For a hardware keyboard.", resources.keyShortcutsSummary(null))
        assertEquals(
            "None. For a hardware keyboard.",
            resources.keyShortcutsSummary(SavedPreferences()),
        )
        val one = SavedKeyBinding(KeyEvent.KEYCODE_N, SHORTCUT_CTRL, "next_tile")
        assertEquals(
            "1 shortcut",
            resources.keyShortcutsSummary(SavedPreferences(keyBindings = listOf(one))),
        )
        assertEquals(
            "2 shortcuts",
            resources.keyShortcutsSummary(
                SavedPreferences(
                    keyBindings =
                        listOf(
                            one,
                            one.copy(
                                key = KeyEvent.KEYCODE_P,
                                action = "prev_tile",
                            ),
                        ),
                ),
            ),
        )
    }

    @Test
    fun settingsSummarizeTheExtraKeyRows() {
        val resources = activity.get().resources
        assertEquals(
            "14 keys in 2 rows above the keyboard",
            resources.extraKeysSummary(SavedPreferences()),
        )
        assertEquals(
            "1 key in 1 row above the keyboard",
            resources.extraKeysSummary(
                SavedPreferences(extraKeys = listOf("esc"), extraKeyRows = 1),
            ),
        )
        assertEquals(
            "1 key in 1 row above the keyboard",
            resources.extraKeysSummary(SavedPreferences(extraKeys = listOf("esc"))),
        )
        assertEquals(
            "0 keys in 1 row above the keyboard",
            resources.extraKeysSummary(SavedPreferences(extraKeys = emptyList())),
        )
        assertEquals("Unavailable until the workspace loads", resources.extraKeysSummary(null))
        val macro = SavedMacro("macro_1", "gs", "git status")
        assertEquals(
            "2 keys in 1 row above the keyboard",
            resources.extraKeysSummary(
                SavedPreferences(
                    extraKeys = listOf("esc", macro.id, "macro_9"),
                    extraKeyRows = 1,
                    extraKeyMacros = listOf(macro),
                ),
            ),
        )
    }

    @Test
    fun tappingSettingsRowTextTogglesSwitchesAndOpensSubScreens() {
        val f = workspaceFixture(desktopCollection().copy(autoResume = false))
        var keysEdited = 0
        var shortcutsEdited = 0
        var supportOpened = 0
        var aboutOpened = 0
        var sshKeysOpened = 0
        try {
            content {
                MaterialTheme {
                    WorkspaceSettingsScreen(
                        settings = f.owner.settings,
                        onEditKeys = { keysEdited++ },
                        onEditShortcuts = { shortcutsEdited++ },
                        onSupport = { supportOpened++ },
                        onAbout = { aboutOpened++ },
                        onSshKeys = { sshKeysOpened++ },
                    )
                }
            }
            // While loading, editor rows stay off even when tapping their text.
            compose.onNodeWithText("Extra keys").performScrollTo().assertIsNotEnabled()
            compose.onNodeWithText("Keyboard shortcuts").performScrollTo().assertIsNotEnabled()

            onMain { f.owner.foregroundEntry(deliberate = false) }
            compose.waitUntil(2_000) { f.owner.settings.state.value.loaded }

            // Tapping switch row text toggles switches, including where contentDescription differs.
            compose
                .onNodeWithText("Scale content when resizing tiles")
                .performScrollTo()
                .performClick()
            compose.waitUntil(2_000) { f.preferencesRepo.saved.scaleTilesOnResize }
            compose
                .onNodeWithText("Limit terminal output to 30 fps")
                .performScrollTo()
                .performClick()
            compose.waitUntil(2_000) { f.preferencesRepo.saved.limitOutputFrameRate }
            compose
                .onNodeWithText("Show edit button on extra keys")
                .performScrollTo()
                .performClick()
            compose.waitUntil(2_000) { !f.preferencesRepo.saved.showExtraKeysEditButton }

            // Tapping navigation/editor row text invokes each destination callback.
            compose.onNodeWithText("Extra keys").performScrollTo().performClick()
            compose.onNodeWithText("Keyboard shortcuts").performScrollTo().performClick()
            compose.onNodeWithText("Manage keys").performScrollTo().performClick()
            compose.onNodeWithText("Diagnostics and bug reports").performScrollTo().performClick()
            compose.onNodeWithText("About TNTmux").performScrollTo().performClick()
            compose.runOnIdle {
                assertEquals(1, keysEdited)
                assertEquals(1, shortcutsEdited)
                assertEquals(1, sshKeysOpened)
                assertEquals(1, supportOpened)
                assertEquals(1, aboutOpened)
            }
        } finally {
            compose.runOnIdle {
                activity.get().setContent {}
                f.close()
            }
        }
    }
}
