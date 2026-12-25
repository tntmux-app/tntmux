package com.tntmux.core.model

import com.tntmux.core.input.ExtraKeyCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionCodecTest {
    private fun host() = SavedHost("host-id", "Host", "host", port = 2222, user = "user")

    @Test
    fun outputFrameCapRoundTripsAndLegacyRecordsLeaveItOff() {
        val saved = SavedPreferences(limitOutputFrameRate = true)
        assertEquals(saved, PreferencesCodec.decode(PreferencesCodec.encode(saved)))
        val encoded =
            PreferencesCodec.encode(saved.copy(limitOutputFrameRate = false)).decodeToString()
        assertTrue(encoded.contains("\"limitOutputFrameRate\":false"))
        val legacy =
            PreferencesCodec.decode(
                encoded.replace(",\"limitOutputFrameRate\":false", "").encodeToByteArray(),
            )
        assertFalse(legacy.limitOutputFrameRate)
        assertEquals(30f, OUTPUT_CAP_FPS)
    }

    @Test
    fun tileFrameRatesAndTheirMarksRoundTripAndLegacyRecordsTakeTheDecidedDefaults() {
        val saved =
            SavedPreferences(
                tileFrameRates = SavedFrameRates(false, 6, 35, 5),
                showFrameRateClasses = true,
            )
        assertEquals(saved, PreferencesCodec.decode(PreferencesCodec.encode(saved)))
        val encoded = PreferencesCodec.encode(SavedPreferences()).decodeToString()
        assertTrue(
            encoded.contains(
                "\"tileFrameRates\":{\"enabled\":true,\"leftSlopColumns\":3,\"minVisibleAreaPercent\":20,\"reducedFps\":10}",
            ),
        )
        val legacy =
            PreferencesCodec.decode(
                encoded
                    .replace(
                        Regex(",\"tileFrameRates\":\\{[^}]*\\},\"showFrameRateClasses\":false"),
                        "",
                    )
                    .encodeToByteArray(),
            )
        assertEquals(SavedFrameRates(), legacy.tileFrameRates)
        assertFalse(legacy.showFrameRateClasses)
        // Another build's ranges, or a hand edit, read as the values that apply, never fatal.
        val wide =
            encoded.replace(
                "\"leftSlopColumns\":3,\"minVisibleAreaPercent\":20,\"reducedFps\":10",
                "\"leftSlopColumns\":99,\"minVisibleAreaPercent\":-5,\"reducedFps\":120",
            )
        assertNotEquals(encoded, wide)
        assertEquals(
            SavedFrameRates(true, 20, 0, 30),
            PreferencesCodec.decode(wide.encodeToByteArray()).tileFrameRates,
        )
    }

    @Test
    fun wholePixelRowsRoundTripAndLegacyRecordsKeepFractionalRows() {
        val saved = SavedPreferences(wholePixelRows = true)
        assertEquals(saved, PreferencesCodec.decode(PreferencesCodec.encode(saved)))
        val encoded = PreferencesCodec.encode(SavedPreferences()).decodeToString()
        assertTrue(encoded.contains("\"wholePixelRows\":false"))
        assertFalse("opt-in", SavedPreferences().wholePixelRows)
        val legacy = encoded.replace(",\"wholePixelRows\":false", "")
        assertFalse(legacy.contains("wholePixelRows"))
        assertFalse(PreferencesCodec.decode(legacy.encodeToByteArray()).wholePixelRows)
    }

    @Test
    fun keysWithoutKeyboardRoundTripAndLegacyRecordsShowThem() {
        assertTrue("on by default", SavedPreferences().keysWithoutKeyboard)
        val saved = SavedPreferences(keysWithoutKeyboard = false)
        assertEquals(saved, PreferencesCodec.decode(PreferencesCodec.encode(saved)))
        val encoded = PreferencesCodec.encode(saved).decodeToString()
        assertTrue(encoded.contains("\"keysWithoutKeyboard\":false"))
        val legacy = encoded.replace(",\"keysWithoutKeyboard\":false", "")
        assertFalse(legacy.contains("keysWithoutKeyboard"))
        assertTrue(PreferencesCodec.decode(legacy.encodeToByteArray()).keysWithoutKeyboard)
    }

    @Test
    fun showExtraKeysEditButtonRoundTripsAndLegacyRecordsKeepItShown() {
        assertTrue("on by default", SavedPreferences().showExtraKeysEditButton)
        val saved = SavedPreferences(showExtraKeysEditButton = false)
        assertEquals(saved, PreferencesCodec.decode(PreferencesCodec.encode(saved)))
        val encoded = PreferencesCodec.encode(saved).decodeToString()
        assertTrue(encoded.contains("\"showExtraKeysEditButton\":false"))
        val legacy = encoded.replace(",\"showExtraKeysEditButton\":false", "")
        assertFalse(legacy.contains("showExtraKeysEditButton"))
        assertTrue(PreferencesCodec.decode(legacy.encodeToByteArray()).showExtraKeysEditButton)
    }

    @Test
    fun autoSendCrashReportsRoundTripsAndLegacyRecordsKeepItOff() {
        assertFalse("off by default", SavedPreferences().autoSendCrashReports)
        val saved = SavedPreferences(autoSendCrashReports = true)
        assertEquals(saved, PreferencesCodec.decode(PreferencesCodec.encode(saved)))
        val encoded = PreferencesCodec.encode(saved).decodeToString()
        assertTrue(encoded.contains("\"autoSendCrashReports\":true"))
        val legacy = encoded.replace(",\"autoSendCrashReports\":true", "")
        assertFalse(legacy.contains("autoSendCrashReports"))
        assertFalse(PreferencesCodec.decode(legacy.encodeToByteArray()).autoSendCrashReports)
    }

    @Test
    fun keyboardSuggestionsRoundTripAndLegacyRecordsLeaveThemOff() {
        assertFalse("off by default", SavedPreferences().keyboardSuggestions)
        val saved = SavedPreferences(keyboardSuggestions = true)
        assertEquals(saved, PreferencesCodec.decode(PreferencesCodec.encode(saved)))
        val encoded = PreferencesCodec.encode(saved).decodeToString()
        assertTrue(encoded.contains("\"keyboardSuggestions\":true"))
        val legacy = encoded.replace(",\"keyboardSuggestions\":true", "")
        assertFalse(legacy.contains("keyboardSuggestions"))
        assertFalse(PreferencesCodec.decode(legacy.encodeToByteArray()).keyboardSuggestions)
    }

    @Test
    fun accessibilityTextPreferenceRoundTripsAndLegacyRecordsKeepScreenReadersOnly() {
        val saved = SavedPreferences(terminalTextForAllAccessibility = true)
        assertEquals(saved, PreferencesCodec.decode(PreferencesCodec.encode(saved)))
        val encoded =
            PreferencesCodec.encode(saved.copy(terminalTextForAllAccessibility = false))
                .decodeToString()
        assertTrue(encoded.contains("\"terminalTextForAllAccessibility\":false"))
        val legacy =
            PreferencesCodec.decode(
                encoded
                    .replace(",\"terminalTextForAllAccessibility\":false", "")
                    .encodeToByteArray(),
            )
        assertFalse(legacy.terminalTextForAllAccessibility)
    }

    @Test
    fun resizePreferenceAndAnchoredTextRoundTripWhileLegacyRecordsKeepDefaultGridResizing() {
        val tile =
            SavedTile(
                "a",
                host().id,
                host().connectionFingerprint(),
                42u,
                SessionTargetIdentity(1u, 2u, 3u),
                grid = TerminalGrid(80, 24),
                bounds = TileRect(),
                textSize = TileTextSize(13.25f, TerminalGrid(79, 24)),
            )
        val saved = SavedCollection(tiles = listOf(tile), focusedTileId = "a")
        val encoded = CollectionCodec.encode(saved).decodeToString()
        assertEquals(saved, CollectionDocument.decode(encoded.encodeToByteArray()).layout)
        val withoutAnchor = saved.copy(tiles = listOf(tile.copy(textSize = null)))
        val explicitNull =
            CollectionCodec.encode(withoutAnchor)
                .decodeToString()
                .replace("\"bounds\":", "\"textSize\":null,\"bounds\":")
        val restored = CollectionDocument.decode(explicitNull.encodeToByteArray()).layout
        assertEquals(withoutAnchor, restored)
        val settings = SavedPreferences(scaleTilesOnResize = true, snapTilesOnMove = false)
        assertEquals(settings, PreferencesCodec.decode(PreferencesCodec.encode(settings)))
        val defaults = PreferencesCodec.encode(SavedPreferences()).decodeToString()
        assertTrue(defaults.contains("\"scaleTilesOnResize\":false"))
        assertTrue(defaults.contains("\"snapTilesOnMove\":true"))
        val legacy =
            PreferencesCodec.decode(
                defaults
                    .replace(",\"scaleTilesOnResize\":false", "")
                    .replace(",\"snapTilesOnMove\":true", "")
                    .encodeToByteArray(),
            )
        assertFalse(legacy.scaleTilesOnResize)
        assertTrue(legacy.snapTilesOnMove)
        assertNull(restored.tiles.single().textSize)
        assertEquals(tile.grid, restored.tiles.single().grid)
        assertEquals(tile.bounds, restored.tiles.single().bounds)
        for (font in
            listOf(
                0f,
                -1f,
                Float.NaN,
                Float.POSITIVE_INFINITY,
                Float.NEGATIVE_INFINITY,
            )) assertThrows(IllegalArgumentException::class.java) {
            TileTextSize(font, TerminalGrid(80, 24))
        }
        assertThrows(IllegalArgumentException::class.java) { tile.copy(grid = null) }
    }

    @Test
    fun rememberedNamesAreOptionalDisplaySafeAndBoundedLikeTmuxTargets() {
        val tile =
            SavedTile(
                "a",
                host().id,
                host().connectionFingerprint(),
                42u,
                SessionTargetIdentity(1u, 2u, 3u),
                2u,
                sessionName = "main ✓",
                windowName = "x".repeat(MAX_SAVED_NAME),
            )
        val saved = SavedCollection(tiles = listOf(tile))
        assertEquals(saved, CollectionDocument.decode(CollectionCodec.encode(saved)).layout)
        val unnamed = saved.copy(tiles = listOf(tile.copy(sessionName = null, windowName = "")))
        val encoded = CollectionCodec.encode(unnamed).decodeToString()
        assertFalse("legacy builds never see a null name field", encoded.contains("sessionName"))
        assertEquals(unnamed, CollectionDocument.decode(encoded.encodeToByteArray()).layout)
        for (invalid in
            listOf(
                tile.copy(windowName = "x".repeat(MAX_SAVED_NAME + 1)),
                tile.copy(sessionName = "bell\u0007"),
                tile.copy(windowName = "safe\u202eevil"),
            )) assertThrows(IllegalArgumentException::class.java) {
            CollectionCodec.encode(saved.copy(tiles = listOf(invalid)))
        }
        // Writers keep only what a save accepts.
        for (unsafe in
            listOf(
                null,
                "",
                "   ",
                "bell\u0007",
                "safe\u202eevil",
                "x".repeat(MAX_SAVED_NAME + 1),
            )) assertNull(unsafe, rememberedName(unsafe))
        assertEquals(
            "x".repeat(MAX_SAVED_NAME),
            rememberedName(" " + "x".repeat(MAX_SAVED_NAME) + " "),
        )
    }

    @Test
    fun tileLabelsRoundTripStayShortAndNeverMakeTheWorkspaceUnreadable() {
        val tile =
            SavedTile(
                "a",
                host().id,
                host().connectionFingerprint(),
                42u,
                SessionTargetIdentity(1u, 2u, 3u),
                2u,
                label = "api ✓",
            )
        val saved = SavedCollection(tiles = listOf(tile))
        assertEquals(saved, CollectionDocument.decode(CollectionCodec.encode(saved)).layout)
        val unlabeled =
            CollectionCodec.encode(saved.copy(tiles = listOf(tile.copy(label = null))))
                .decodeToString()
        assertFalse("older builds never see a null label", unlabeled.contains("label"))
        assertEquals(
            MAX_TILE_LABEL,
            "x".repeat(MAX_TILE_LABEL).let {
                CollectionDocument.decode(
                        CollectionCodec.encode(
                            saved.copy(tiles = listOf(tile.copy(label = it))),
                        ),
                    )
                    .layout
                    .tiles
                    .single()
                    .label!!
                    .length
            },
        )
        for (invalid in
            listOf("", " api", "x".repeat(MAX_TILE_LABEL + 1), "bell\u0007")) assertThrows(
            invalid,
            IllegalArgumentException::class.java,
        ) {
            CollectionCodec.encode(saved.copy(tiles = listOf(tile.copy(label = invalid))))
        }
        // Another build's label this one would not save is dropped on read, never fatal.
        val newer =
            CollectionCodec.encode(saved)
                .decodeToString()
                .replace("\"label\":\"api ✓\"", "\"label\":\"${"x".repeat(80)}\"")
        assertNull(CollectionDocument.decode(newer.encodeToByteArray()).layout.tiles.single().label)
    }

    @Test
    fun aTilesIdentityFileHostAnEarlierBuildSavedLoadsAsAnSshKeyHostThatAsksForAKey() {
        val legacy =
            """
            {"tiles":[{"id":"tile","pageId":"main","host":{"id":"host-id","displayName":"Host",
            "address":"host","port":2222,"user":"user","authFlavor":"IDENTITY_FILE",
            "identityFile":"/keys/id"},"sessionId":42,
            "identity":{"serverPid":1,"serverStarted":2,"sessionCreated":3},"windowId":2}]}
            """
                .trimIndent()
        val migrated = CollectionDocument.decode(legacy.encodeToByteArray())
        val keyless = host().copy(authFlavor = AuthFlavor.SSH_KEY)
        val tile = migrated.layout.tiles.single()
        assertTrue(tile.matchesHost(keyless))
        assertFalse(tile.matchesHost(keyless.copy(keyId = "another")))
        assertFalse(
            CollectionCodec.encode(migrated.layout).decodeToString().contains("IDENTITY_FILE"),
        )
    }

    @Test
    fun titleBarColorsRoundTripOlderFilesHaveNoneAndAnotherBuildsNeverMakeTheWorkspaceUnreadable() {
        val tile =
            SavedTile(
                "a",
                host().id,
                host().connectionFingerprint(),
                42u,
                SessionTargetIdentity(1u, 2u, 3u),
                2u,
                barColor = "#EF5A3A",
            )
        val colors =
            listOf(
                SessionBarColor("host-id", "dev", "#1E9E8A"),
                SessionBarColor("host-id", "ops ✓", "#5D86CF"),
            )
        val saved = SavedCollection(tiles = listOf(tile), sessionColors = colors)
        assertEquals(saved, CollectionDocument.decode(CollectionCodec.encode(saved)).layout)
        // Older files have none, and older builds never see a tile's null color.
        val plain =
            CollectionCodec.encode(SavedCollection(tiles = listOf(tile.copy(barColor = null))))
                .decodeToString()
        assertFalse(plain.contains("barColor"))
        val legacy =
            CollectionDocument.decode(
                    plain.replace(",\"sessionColors\":[]", "").encodeToByteArray(),
                )
                .layout
        assertEquals(emptyList<SessionBarColor>(), legacy.sessionColors)
        assertNull(legacy.tiles.single().barColor)
        // Writes are strict.
        for (invalid in listOf("#ef5a3a", "EF5A3A", "coral", "")) assertThrows(
            invalid,
            IllegalArgumentException::class.java,
        ) {
            CollectionCodec.encode(saved.copy(tiles = listOf(tile.copy(barColor = invalid))))
        }
        for (invalid in
            listOf(
                SessionBarColor(),
                SessionBarColor("", "dev", "#1E9E8A"),
                SessionBarColor("host-id", " dev", "#1E9E8A"),
                SessionBarColor("host-id", "bell\u0007", "#1E9E8A"),
                SessionBarColor("host-id", "x".repeat(MAX_SAVED_NAME + 1), "#1E9E8A"),
                SessionBarColor("host-id", "dev", "#1e9e8a"),
                colors.first().copy(color = "#5D86CF"),
            )) assertThrows(invalid.toString(), IllegalArgumentException::class.java) {
            CollectionCodec.encode(saved.copy(sessionColors = colors + invalid))
        }
        val most = (1..MAX_SESSION_COLORS).map { SessionBarColor("host-id", "s$it", "#5D86CF") }
        assertEquals(
            most,
            CollectionDocument.decode(CollectionCodec.encode(saved.copy(sessionColors = most)))
                .layout
                .sessionColors,
        )
        assertThrows(IllegalArgumentException::class.java) {
            CollectionCodec.encode(
                saved.copy(sessionColors = most + SessionBarColor("host-id", "more", "#5D86CF")),
            )
        }
        // Another build's (other limits, a hand edit): each invalid one dropped, a session's first
        // kept, never fatal.
        val encoded = CollectionCodec.encode(saved).decodeToString()
        val newer =
            encoded
                .replace("\"barColor\":\"#EF5A3A\"", "\"barColor\":\"infrared\"")
                .replace(
                    "\"sessionColors\":[",
                    "\"sessionColors\":[{\"hostId\":\"host-id\",\"session\":\"dev\",\"color\":\"9a6fd0\"}," +
                        "{\"session\":\"no host\",\"color\":\"#9A6FD0\"},{\"hostId\":\"host-id\",\"session\":\"x\",\"color\":\"teal\"},",
                )
        val read = CollectionDocument.decode(newer.encodeToByteArray()).layout
        assertNull(read.tiles.single().barColor)
        assertEquals(
            "normalized",
            listOf(SessionBarColor("host-id", "dev", "#9A6FD0"), colors.last()),
            read.sessionColors,
        )
        assertEquals(
            "#EF5A3A",
            CollectionDocument.decode(
                    encoded
                        .replace("\"barColor\":\"#EF5A3A\"", "\"barColor\":\"ef5a3a\"")
                        .encodeToByteArray(),
                )
                .layout
                .tiles
                .single()
                .barColor,
        )
        val many =
            encoded.replace(
                "\"sessionColors\":[",
                "\"sessionColors\":[" +
                    (1..MAX_SESSION_COLORS).joinToString("") {
                        "{\"hostId\":\"h\",\"session\":\"s$it\",\"color\":\"#5D86CF\"},"
                    },
            )
        assertEquals(
            MAX_SESSION_COLORS,
            CollectionDocument.decode(many.encodeToByteArray()).layout.sessionColors.size,
        )
    }

    @Test
    fun emptyAndBoundCollectionsRoundTripWithoutSecretsOrNativeState() {
        val initial = SavedCollection()
        assertEquals(initial, CollectionDocument.decode(CollectionCodec.encode(initial)).layout)
        val tile =
            SavedTile(
                "tile",
                host().id,
                host().connectionFingerprint(),
                42u,
                SessionTargetIdentity(123u, 100u, 101u),
                2u,
                7u,
            )
        val saved = initial.copy(tiles = listOf(tile), focusedTileId = tile.id, autoResume = false)
        val bytes = CollectionCodec.encode(saved)
        assertEquals(saved, CollectionDocument.decode(bytes).layout)
        assertFalse(bytes.decodeToString().contains("seedRows"))
        val compatible = bytes.decodeToString().dropLast(1) + ",\"futureMetadata\":1}"
        assertEquals(saved, CollectionDocument.decode(compatible.encodeToByteArray()).layout)
    }

    @Test
    fun invalidSchemaOwnersAndFocusAreRejectedRatherThanNormalized() {
        val tile =
            SavedTile(
                "a",
                host().id,
                host().connectionFingerprint(),
                42u,
                SessionTargetIdentity(1u, 2u, 3u),
            )
        val base = SavedCollection(tiles = listOf(tile), focusedTileId = "a")
        val invalid =
            listOf(
                base.copy(schema = 1),
                base.copy(schema = 2),
                base.copy(tiles = listOf(tile, tile)),
                base.copy(tiles = listOf(tile.copy(id = " "))),
                base.copy(tiles = listOf(tile.copy(hostId = ""))),
                base.copy(tiles = listOf(tile.copy(hostFingerprint = "invalid"))),
                base.copy(tiles = listOf(tile.copy(paneId = 7u))),
                base.copy(tiles = listOf(tile, tile.copy(id = "b"))),
                base.copy(focusedTileId = "missing"),
                base.copy(fullscreenTileId = "other"),
            )
        invalid.forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { CollectionCodec.encode(value) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            CollectionDocument.decode(byteArrayOf(-1))
        }
    }

    @Test
    fun v2MultiPageMigrationPreservesSelectedPageAndOffsetsOtherPagesWithoutOverlap() {
        val fp = host().connectionFingerprint()
        val multiPage =
            """
            {
              "schema": 2,
              "pages": [
                {"id": "first", "name": "First", "viewport": {"x": 10.0, "y": 20.0, "zoom": 1.5}},
                {"id": "second", "name": "Second", "viewport": {"x": -5.0, "y": 4.0, "zoom": 0.9}},
                {"id": "empty", "name": "Empty"},
                {"id": "third", "name": "Third"}
              ],
              "pageId": "second",
              "focusedTileId": "b",
              "tiles": [
                {"id": "a1", "pageId": "first", "hostId": "h", "hostFingerprint": "$fp", "sessionId": 1, "identity": {"serverPid": 1, "serverStarted": 2, "sessionCreated": 3}, "windowId": 1},
                {"id": "b", "pageId": "second", "hostId": "h", "hostFingerprint": "$fp", "sessionId": 1, "identity": {"serverPid": 1, "serverStarted": 2, "sessionCreated": 3}, "windowId": 2, "bounds": {"x": 100.0, "y": 50.0, "width": 600.0, "height": 400.0}},
                {"id": "a2", "pageId": "first", "hostId": "h", "hostFingerprint": "$fp", "sessionId": 1, "identity": {"serverPid": 1, "serverStarted": 2, "sessionCreated": 3}, "windowId": 3},
                {"id": "c", "pageId": "third", "hostId": "h", "hostFingerprint": "$fp", "sessionId": 1, "identity": {"serverPid": 1, "serverStarted": 2, "sessionCreated": 3}, "windowId": 4, "bounds": {"x": -40.0, "y": 10.0, "width": 500.0, "height": 300.0}}
              ]
            }
            """
                .trimIndent()
        val migrated = CollectionDocument.decode(multiPage.encodeToByteArray()).layout
        assertEquals(COLLECTION_SCHEMA, migrated.schema)
        assertEquals(DesktopViewport(-5f, 4f, 0.9f), migrated.viewport)
        assertEquals("b", migrated.focusedTileId)
        assertEquals(listOf("a1", "b", "a2", "c"), migrated.tiles.map { it.id })
        val byId = migrated.tiles.associateBy { it.id }
        // Selected page keeps its exact coordinates.
        assertEquals(TileRect(100f, 50f, 600f, 400f), byId.getValue("b").bounds)
        // First page's unplaced tiles materialized at (0,0) and (32,32), then shifted past 700 + 64
        // = 764.
        assertEquals(TileRect(764f, 0f, 640f, 480f), byId.getValue("a1").bounds)
        assertEquals(TileRect(796f, 32f, 640f, 480f), byId.getValue("a2").bounds)
        // Third page shifted past first page's max right (796 + 640 = 1436) + 64 = 1500.
        assertEquals(TileRect(1500f, 10f, 500f, 300f), byId.getValue("c").bounds)
    }

    @Test
    fun v2MigrationHandlesEmptySelectedPageClampsExtremeBoundsAndRejectsCorruptPages() {
        val fp = host().connectionFingerprint()
        val emptySelected =
            """
            {
              "schema": 2,
              "pages": [
                {"id": "empty", "name": "Empty", "viewport": {"x": 10.0, "y": 20.0, "zoom": 1.0}},
                {"id": "work", "name": "Work"}
              ],
              "pageId": "empty",
              "tiles": [
                {"id": "a", "pageId": "work", "hostId": "h", "hostFingerprint": "$fp", "sessionId": 1, "identity": {"serverPid": 1, "serverStarted": 2, "sessionCreated": 3}, "windowId": 1, "bounds": {"x": 999900.0, "y": 0.0, "width": 640.0, "height": 480.0}}
              ]
            }
            """
                .trimIndent()
        val migratedEmpty = CollectionDocument.decode(emptySelected.encodeToByteArray()).layout
        assertNull("fit migrated tiles instead of empty page camera", migratedEmpty.viewport)
        assertEquals(TileRect(999900f, 0f, 640f, 480f), migratedEmpty.tiles.single().bounds)

        val extreme =
            """
            {
              "schema": 2,
              "pages": [{"id": "a", "name": "A"}, {"id": "b", "name": "B"}],
              "pageId": "a",
              "tiles": [
                {"id": "t1", "pageId": "a", "hostId": "h", "hostFingerprint": "$fp", "sessionId": 1, "identity": {"serverPid": 1, "serverStarted": 2, "sessionCreated": 3}, "windowId": 1, "bounds": {"x": 999900.0, "y": 0.0, "width": 640.0, "height": 480.0}},
                {"id": "t2", "pageId": "b", "hostId": "h", "hostFingerprint": "$fp", "sessionId": 1, "identity": {"serverPid": 1, "serverStarted": 2, "sessionCreated": 3}, "windowId": 2, "bounds": {"x": 0.0, "y": 0.0, "width": 640.0, "height": 480.0}}
              ]
            }
            """
                .trimIndent()
        val clamped = CollectionDocument.decode(extreme.encodeToByteArray()).layout
        assertEquals(1_000_000f, clamped.tiles[1].bounds!!.x)

        val corrupt =
            listOf(
                """{"schema":2,"pages":[],"pageId":"main","tiles":[]}""",
                """{"schema":2,"pages":[{"id":"main","name":"Main"}],"pageId":"gone","tiles":[]}""",
                """{"schema":2,"pages":[{"id":"main","name":"Main"},{"id":"main","name":"Dup"}],"pageId":"main","tiles":[]}""",
                """{"schema":2,"pages":[{"id":"main","name":" "}],"pageId":"main","tiles":[]}""",
                """{"schema":2,"pages":[{"id":" ","name":"Main"}],"pageId":" ","tiles":[]}""",
                """{"schema":2,"pages":[{"id":"main","name":"Main"}],"pageId":"main","tiles":[{"id":"t","hostId":"h","hostFingerprint":"$fp","sessionId":1,"identity":{"serverPid":1,"serverStarted":2,"sessionCreated":3}}]}""",
                """{"schema":2,"pages":[{"id":"main","name":"Main"}],"pageId":"main","tiles":[{"id":"t","pageId":"gone","hostId":"h","hostFingerprint":"$fp","sessionId":1,"identity":{"serverPid":1,"serverStarted":2,"sessionCreated":3}}]}""",
                """{"schema":2,"pages":[{"id":"123","name":"Main"}],"pageId":123,"tiles":[]}""",
                """{"schema":2,"pages":[{"id":"123","name":"Main"}],"pageId":"123","tiles":[{"id":"t","pageId":123,"hostId":"h","hostFingerprint":"$fp","sessionId":1,"identity":{"serverPid":1,"serverStarted":2,"sessionCreated":3}}]}""",
                """{"schema":2,"pages":[{"id":"main","name":"Main"}],"pageId":null,"tiles":[]}""",
                """{"schema":2,"pages":[{"id":"a","name":"A"},{"id":"b","name":"B"}],"pageId":"a","focusedTileId":"t","tiles":[{"id":"t","pageId":"b","hostId":"h","hostFingerprint":"$fp","sessionId":1,"identity":{"serverPid":1,"serverStarted":2,"sessionCreated":3}}]}""",
                """{"schema":"2","pages":[{"id":"main","name":"Main"}],"pageId":"main","tiles":[]}""",
                """{"schema":99,"tiles":[]}""",
            )
        corrupt.forEach { raw ->
            assertThrows(raw, IllegalArgumentException::class.java) {
                CollectionDocument.decode(raw.encodeToByteArray())
            }
        }
    }

    @Test
    fun legacyPageExtraKeysAreSkippedAndShortcutsAreDroppedOnPreferencesDecode() {
        val raw =
            """
            {
              "schema": 1,
              "extraKeys": ["esc", "next_page", "prev_page", "next_tile"],
              "keyBindings": [
                {"key": 48, "modifiers": 5, "action": "next_page"},
                {"key": 49, "modifiers": 5, "action": "prev_page"},
                {"key": 50, "modifiers": 5, "action": "next_tile"}
              ]
            }
            """
                .trimIndent()
        val decoded = PreferencesCodec.decode(raw.encodeToByteArray())
        assertEquals(
            listOf("esc", "next_tile"),
            ExtraKeyCatalog.resolve(decoded.extraKeys, decoded.extraKeyMacros).map { it.id },
        )
        assertEquals(listOf("next_tile"), decoded.keyBindings.map { it.action })
    }
}
