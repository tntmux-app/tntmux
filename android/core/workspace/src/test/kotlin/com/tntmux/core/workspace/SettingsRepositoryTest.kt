package com.tntmux.core.workspace

import com.tntmux.core.model.SavedFrameRates
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.testing.CollectionFixture
import com.tntmux.core.testing.twoTileCollection
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A Settings switch: the edit that sets its preference, and how to read the preference back. */
private class Switch(
    val edit: SavedPreferences.(Boolean) -> SavedPreferences,
    val saved: (SavedPreferences) -> Boolean,
)

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsRepositoryTest {
    @Test
    fun eachSettingsSwitchIsOneAcknowledgedWriteOfItsOwnPreference() = runTest {
        // Settings' switches (WorkspaceSettings), Scale content among them: each turns its
        // preference over and back, one acknowledged write each, which the state Settings reads
        // then shows, and leaves every other switch's as it was.
        val f = CollectionFixture(this, twoTileCollection())
        f.owner.foregroundEntry()
        runCurrent()
        val settings = f.owner.settings
        val switches =
            listOf(
                Switch({ copy(scaleTilesOnResize = it) }, SavedPreferences::scaleTilesOnResize),
                Switch({ copy(snapTilesOnMove = it) }, SavedPreferences::snapTilesOnMove),
                Switch({ copy(limitOutputFrameRate = it) }, SavedPreferences::limitOutputFrameRate),
                Switch({ copy(showFrameRateClasses = it) }, SavedPreferences::showFrameRateClasses),
                Switch({ copy(wholePixelRows = it) }, SavedPreferences::wholePixelRows),
                Switch({ copy(keysWithoutKeyboard = it) }, SavedPreferences::keysWithoutKeyboard),
                Switch(
                    { copy(showExtraKeysEditButton = it) },
                    SavedPreferences::showExtraKeysEditButton,
                ),
                Switch(
                    { copy(terminalTextForAllAccessibility = it) },
                    SavedPreferences::terminalTextForAllAccessibility,
                ),
                Switch({ copy(keyboardSuggestions = it) }, SavedPreferences::keyboardSuggestions),
                Switch({ copy(recognizePrograms = it) }, SavedPreferences::recognizePrograms),
                Switch({ copy(autoSendCrashReports = it) }, SavedPreferences::autoSendCrashReports),
            )
        fun others(at: Int) =
            switches.filterIndexed { other, _ -> other != at }.map { it.saved(f.preferences.saved) }
        for ((at, switch) in switches.withIndex()) {
            val was = switch.saved(f.preferences.saved)
            for (on in listOf(!was, was)) {
                val before = others(at)
                val writes = f.preferences.writes
                assertTrue(settings.update { switch.edit(it, on) }.also { runCurrent() }.await())
                assertEquals("switch $at", on, switch.saved(f.preferences.saved))
                assertEquals(
                    "switch $at, as Settings reads it",
                    on,
                    switch.saved(settings.state.value.preferences),
                )
                assertEquals("switch $at", before, others(at))
                assertEquals(writes + 1, f.preferences.writes)
            }
        }
        f.finish()
    }

    @Test
    fun eachWriteAppliesToTheNewestRatesAndKeepsThemInRange() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.owner.foregroundEntry()
        runCurrent()
        val settings = f.owner.settings
        fun rates(transform: (SavedFrameRates) -> SavedFrameRates) = settings.update {
            it.copy(tileFrameRates = transform(it.tileFrameRates))
        }
        // The watched-tile rule's steps each apply to the newest saved rates.
        val slop = rates { it.copy(leftSlopColumns = it.leftSlopColumns + 1) }
        val area = rates { it.copy(minVisibleAreaPercent = it.minVisibleAreaPercent - 5) }
        runCurrent()
        assertTrue(slop.await())
        assertTrue(area.await())
        assertEquals(
            SavedFrameRates(leftSlopColumns = 4, minVisibleAreaPercent = 15),
            f.preferences.saved.tileFrameRates,
        )
        val wide = rates { it.copy(leftSlopColumns = 99, reducedFps = 0) }
        runCurrent()
        assertTrue(wide.await())
        val inRange =
            SavedFrameRates(leftSlopColumns = 20, minVisibleAreaPercent = 15, reducedFps = 1)
        assertEquals(inRange, f.preferences.saved.tileFrameRates)
        assertEquals(inRange, settings.state.value.preferences.tileFrameRates)

        // Window sizing writes also coerce screen share and off-screen release into range.
        val sizing = settings.update {
            it.copy(
                windowSizing =
                    com.tntmux.core.model.SavedWindowSizing(
                        mode = com.tntmux.core.model.WindowSizingMode.ADAPTIVE,
                        minViewportAreaPercent = 2,
                        offscreenReleaseSeconds = 9999,
                    ),
            )
        }
        runCurrent()
        assertTrue(sizing.await())
        val coercedSizing =
            com.tntmux.core.model.SavedWindowSizing(
                mode = com.tntmux.core.model.WindowSizingMode.ADAPTIVE,
                minViewportAreaPercent = com.tntmux.core.model.MIN_VIEWPORT_AREA_PERCENT,
                offscreenReleaseSeconds = com.tntmux.core.model.MAX_OFFSCREEN_RELEASE_SECONDS,
            )
        assertEquals(coercedSizing, f.preferences.saved.windowSizing)
        assertEquals(coercedSizing, settings.state.value.preferences.windowSizing)
        f.finish()
    }

    @Test
    fun writesPassTheWorkspacesGateAndReportItsErrors() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        val settings = f.owner.settings
        f.preferences.saved = SavedPreferences(keyboardSuggestions = true)
        // Until the workspace loads, Settings shows the defaults and can't save.
        assertEquals(SettingsState(), settings.state.value)
        assertFalse(settings.state.value.editable)
        val early = settings.update { it.copy(recognizePrograms = false) }
        runCurrent()
        assertFalse(early.await())
        assertEquals("Load the workspace first", settings.state.value.error)
        assertEquals(settings.state.value.error, f.owner.state.value.error)
        assertEquals(0, f.preferences.writes)

        f.owner.foregroundEntry()
        runCurrent()
        assertEquals(
            SettingsState(
                SavedPreferences(keyboardSuggestions = true),
                loaded = true,
                editable = true,
            ),
            settings.state.value,
        )
        assertTrue(settings.state.value.editable)

        // A failed write keeps the saved preferences and shows its error as the workspace's.
        f.preferences.writeFailure = IOException("disk full")
        val failed = settings.update { it.copy(recognizePrograms = false) }
        runCurrent()
        assertFalse(failed.await())
        assertEquals("disk full", settings.state.value.error)
        assertEquals("disk full", f.owner.state.value.error)
        assertTrue(settings.state.value.preferences.recognizePrograms)
        f.preferences.writeFailure = null
        // A write that saves clears it.
        assertTrue(
            settings.update { it.copy(recognizePrograms = false) }.also { runCurrent() }.await(),
        )
        assertNull(settings.state.value.error)
        assertFalse(settings.state.value.preferences.recognizePrograms)

        // While Exit writes the layout, Settings can't save, and a write queued behind it fails.
        f.repo.writeGate = CompletableDeferred()
        f.repo.gateOnWrite = f.repo.writes + 1
        val exit = f.owner.exit()
        runCurrent()
        assertFalse(settings.state.value.editable)
        val refused = settings.update { it.copy(recognizePrograms = true) }
        runCurrent()
        f.repo.writeGate!!.complete(Unit)
        assertFalse(refused.await())
        assertFalse(f.preferences.saved.recognizePrograms)
        // Once Exit ends, Settings can save again.
        exit.join()
        assertTrue(settings.state.value.editable)
        f.finish()
    }
}
