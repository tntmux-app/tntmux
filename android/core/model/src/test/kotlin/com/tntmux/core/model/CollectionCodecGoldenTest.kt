package com.tntmux.core.model

import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SHORTCUT_SHIFT
import com.tntmux.core.input.SavedKeyBinding
import com.tntmux.core.input.SavedMacro
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** All optional fields are present in each golden. */
class CollectionCodecGoldenTest {
    @Test
    fun theFullyPopulatedWorkspaceKeepsItsExactStoredBytes() {
        val layout =
            SavedCollection(
                schema = COLLECTION_SCHEMA,
                tiles =
                    listOf(
                        SavedTile(
                            id = "tile-1",
                            hostId = "host-1",
                            hostFingerprint =
                                "c67935f46283a81a19ce689476d107d58eaac7407b3e06b3eea1c3322ed093f9",
                            sessionId = 42uL,
                            identity = SessionTargetIdentity(123uL, 1700000000uL, 1700000001uL),
                            windowId = 7uL,
                            paneId = 9uL,
                            grid = TerminalGrid(100, 30),
                            bounds = TileRect(-32.5f, 48f, 800f, 600f),
                            textSize = TileTextSize(13.25f, TerminalGrid(80, 24)),
                            sessionName = "dev ✓",
                            windowName = "editor",
                            label = "Daily",
                            barColor = "#EF5A3A",
                        ),
                    ),
                viewport = DesktopViewport(12.5f, -24f, 1.25f),
                focusedTileId = "tile-1",
                autoResume = false,
                fullscreenTileId = "tile-1",
                sessionColors = listOf(SessionBarColor("host-1", "dev ✓", "#1E9E8A")),
            )
        val preferences =
            SavedPreferences(
                scaleTilesOnResize = true,
                limitOutputFrameRate = true,
                terminalTextForAllAccessibility = true,
                extraKeys = listOf("esc", "ctrl", "next_tile", "macro_1"),
                extraKeyRows = 1,
                keysWithoutKeyboard = false,
                tileFrameRates =
                    SavedFrameRates(
                        enabled = false,
                        leftSlopColumns = 7,
                        minVisibleAreaPercent = 35,
                        reducedFps = 12,
                    ),
                showFrameRateClasses = true,
                wholePixelRows = true,
                keyBindings =
                    listOf(SavedKeyBinding(48, SHORTCUT_CTRL or SHORTCUT_SHIFT, "next_tile")),
                keyboardSuggestions = true,
                recognizePrograms = false,
                extraKeyMacros =
                    listOf(SavedMacro("macro_1", "Say ✓", "echo \"hello\"\nnext\t\\path")),
                snapTilesOnMove = false,
                windowSizing =
                    SavedWindowSizing(
                        mode = WindowSizingMode.FOCUS_ONLY,
                        minViewportAreaPercent = 65,
                        offscreenReleaseSeconds = 45,
                    ),
                showExtraKeysEditButton = false,
                autoSendCrashReports = true,
            )
        fun fixture(name: String): ByteArray =
            requireNotNull(javaClass.getResourceAsStream("/$name")).use { it.readBytes() }
        val layoutBytes = fixture("collection-v3.json")
        val preferenceBytes = fixture("preferences-v1.json")
        val current = CollectionDocument.decode(layoutBytes)
        assertEquals(layout, current.layout)
        assertNull("the current format has no preferences to move", current.preferencesToMigrate)
        assertArrayEquals(layoutBytes, CollectionCodec.encode(layout))
        assertEquals(preferences, PreferencesCodec.decode(preferenceBytes))
        assertArrayEquals(preferenceBytes, PreferencesCodec.encode(preferences))

        val v2Bytes = fixture("collection-v2.json")
        val migratedV2 = CollectionDocument.decode(v2Bytes)
        assertEquals(layout, migratedV2.layout)
        assertNull(migratedV2.preferencesToMigrate)
        assertArrayEquals(layoutBytes, CollectionCodec.encode(migratedV2.layout))

        val oldBytes = fixture("collection-v1.json")
        val migrated = CollectionDocument.decode(oldBytes)
        assertEquals(layout, migrated.layout)
        val migratedPreferences =
            preferences.copy(
                snapTilesOnMove = true,
                windowSizing = SavedWindowSizing(),
                showExtraKeysEditButton = true,
                autoSendCrashReports = false,
            )
        assertEquals(migratedPreferences, migrated.preferencesToMigrate)
        assertArrayEquals(layoutBytes, CollectionCodec.encode(migrated.layout))
        assertArrayEquals(
            PreferencesCodec.encode(migratedPreferences),
            PreferencesCodec.encode(requireNotNull(migrated.preferencesToMigrate)),
        )
    }
}
